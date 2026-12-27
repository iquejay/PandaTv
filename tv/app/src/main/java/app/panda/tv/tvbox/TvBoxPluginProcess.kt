package app.panda.tv.tvbox

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Build
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.webkit.WebView
import app.panda.tv.model.Json
import app.panda.tv.net.PublicNetwork
import app.panda.tv.storage.writeAtomic
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal const val TVBOX_PLUGIN_PROCESS = ":tvbox_plugins"

private const val INTERFACE = "app.panda.tv.tvbox.PluginProcess"
private const val REQUEST = IBinder.FIRST_CALL_TRANSACTION
private const val MAX_HEADER = 64 * 1024
private const val MAX_ARGUMENTS = 96 * 1024
private const val MAX_RESULT = 16 * 1024 * 1024
private const val RETRY_DELAY_MS = 60_000L
private val gson = Gson()
private class PluginProcessExited(cause: Throwable) : IOException("TVBox 插件进程退出，正在尝试其他片源", cause)

internal data class TvBoxPluginReply(
    val error: String? = null,
    val status: Int = 0,
    val mime: String = "application/octet-stream",
    val headers: Map<String, String> = emptyMap(),
)

private fun snapshotFile(context: Context, channel: String = "tv") = File(context.cacheDir, "tvbox-plugin-$channel-configs.json")

internal class TvBoxPluginProcess(private val context: Context, private val channel: String = "tv", private val proxyPort: () -> Int) {
    private val bindingLock = Object()
    private var bound = false
    private var binder: IBinder? = null
    @Volatile private var revision = ""
    private val failedPlugins = ConcurrentHashMap<String, Long>()
    private val proxyPlugins = LinkedHashMap<String, String>()

    private val connection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) = synchronized(bindingLock) {
            if (bound) binder = service
            bindingLock.notifyAll()
        }

        override fun onServiceDisconnected(name: ComponentName) = synchronized(bindingLock) {
            binder = null
            bindingLock.notifyAll()
        }

        override fun onBindingDied(name: ComponentName) = unbind()
        override fun onNullBinding(name: ComponentName) = unbind()
    }

    @Synchronized
    fun setConfigs(configs: List<TvBoxConfig>) {
        val next = UUID.randomUUID().toString()
        writeAtomic(snapshotFile(context, channel), "$next\n${gson.toJson(configs.toTypedArray())}".toByteArray(Charsets.UTF_8))
        revision = next
    }

    fun clearFailure(sha256: String) { failedPlugins.remove(sha256) }

    fun <T> call(operation: String, arguments: List<String>, resultType: Class<T>, plugin: String?, timeoutMs: Long = 0L): T? {
        val args = gson.toJson(arguments)
        fun read(): T? = request(operation, args, plugin, timeoutMs).input.use { input ->
            gson.fromJson(PublicNetwork.readLimited(input, -1, MAX_RESULT).toString(Charsets.UTF_8), resultType)
        }
        return try { read() } catch (error: PluginProcessExited) {
            if (operation == "action" || operation == "cloud" || operation == "quarkWrite") throw error
            read()
        }
    }

    fun rememberProxy(url: String, plugin: String?) {
        if (plugin == null) return
        val query = runCatching { URI(url).rawQuery }.getOrNull() ?: return
        val id = query.split('&').firstOrNull { it.startsWith("${TvBoxSpiderRuntime.PROXY_JAR_PARAM}=") }
            ?.substringAfter('=') ?: return
        synchronized(proxyPlugins) {
            if (proxyPlugins.size >= 256) proxyPlugins.remove(proxyPlugins.keys.first())
            proxyPlugins[id] = plugin
        }
    }

    fun proxy(params: Map<String, String>): Array<Any>? {
        val plugin = synchronized(proxyPlugins) { proxyPlugins[params[TvBoxSpiderRuntime.PROXY_JAR_PARAM]] }
        val result = try { request("proxy", gson.toJson(params), plugin) } catch (_: IOException) { return null }
        if (result.header.status == 0) {
            result.input.close()
            return null
        }
        return arrayOf(result.header.status, result.header.mime, result.input, result.header.headers)
    }

    fun syncCloud() {
        if (synchronized(bindingLock) { binder?.isBinderAlive } == true) call("cloud", emptyList(), String::class.java, null)
    }

    fun unbind(): Unit = synchronized(bindingLock) {
        binder = null
        if (bound) {
            bound = false
            runCatching { context.unbindService(connection) }
        }
        bindingLock.notifyAll()
    }

    private fun connected(): IBinder = synchronized(bindingLock) {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Plugin calls must run off the UI thread" }
        if (!bound) {
            bound = context.bindService(Intent(context, TvBoxPluginService::class.java), connection, Context.BIND_AUTO_CREATE)
            if (!bound) throw IOException("无法连接 TVBox 插件进程")
        }
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        while (true) {
            binder?.takeIf { it.isBinderAlive }?.let { return@synchronized it }
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0 || !bound) throw IOException("TVBox 插件进程未就绪")
            bindingLock.wait(remaining)
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable")
    }

    private class Response(val header: TvBoxPluginReply, val input: DataInputStream)

    private fun checkPlugin(plugin: String?) {
        if (plugin != null && (failedPlugins[plugin] ?: 0L) > SystemClock.elapsedRealtime()) {
            throw IOException("TVBox 插件刚刚退出，暂时跳过该片源")
        }
    }

    private fun awaitPipeReadable(pipe: ParcelFileDescriptor, deadlineMs: Long) {
        if (deadlineMs <= 0L) return
        val pollFd = StructPollfd().apply {
            fd = pipe.fileDescriptor
            events = OsConstants.POLLIN.toShort()
        }
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("请求已取消")
            val remaining = deadlineMs - SystemClock.elapsedRealtime()
            if (remaining <= 0L) throw SocketTimeoutException("TVBox 插件响应超时")
            val ready = try {
                Os.poll(arrayOf(pollFd), remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            } catch (error: ErrnoException) {
                if (error.errno == OsConstants.EINTR) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("请求已取消")
                    continue
                }
                throw IOException("TVBox 插件读取失败", error)
            }
            if (ready == 0) throw SocketTimeoutException("TVBox 插件响应超时")
            return
        }
    }

    private fun request(operation: String, args: String, plugin: String?, timeoutMs: Long = 0L): Response {
        checkPlugin(plugin)
        if (args.length > MAX_ARGUMENTS) throw IOException("TVBox 插件请求过大")
        val target = connected()
        checkPlugin(plugin)
        val deadlineMs = if (timeoutMs > 0L) SystemClock.elapsedRealtime() + timeoutMs else 0L
        var proxyPlugin: String? = null
        fun asProcessError(error: Throwable): Throwable {
            if (error is PluginProcessExited || error is InterruptedIOException) return error
            val dead = error is DeadObjectException || !target.isBinderAlive || error.message == "Remote side is dead"
            if (!dead) return error
            // Only a proxy whose owner was identified by the worker can attribute a process crash to a JAR.
            proxyPlugin?.let { failedPlugins[it] = SystemClock.elapsedRealtime() + RETRY_DELAY_MS }
            return PluginProcessExited(error)
        }
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        var input: DataInputStream? = null
        try {
            request.writeInterfaceToken(INTERFACE)
            request.writeString(channel)
            request.writeString(revision)
            request.writeInt(proxyPort())
            request.writeString(operation)
            request.writeString(args)
            if (!target.transact(REQUEST, request, reply, 0)) throw IOException("TVBox 插件进程未响应")
            reply.readException()
            val pipe = ParcelFileDescriptor.CREATOR.createFromParcel(reply)
            input = DataInputStream(object : FilterInputStream(ParcelFileDescriptor.AutoCloseInputStream(pipe)) {
                override fun read(): Int {
                    awaitPipeReadable(pipe, deadlineMs)
                    return runCatching { super.read() }.getOrElse { throw asProcessError(it) }
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    awaitPipeReadable(pipe, deadlineMs)
                    return runCatching { super.read(b, off, len) }.getOrElse { throw asProcessError(it) }
                }
            })
            if (operation == "proxy") proxyPlugin = input.readUTF().takeIf { it.isNotEmpty() }
            val size = input.readInt()
            if (size !in 1..MAX_HEADER) throw IOException("TVBox 插件响应无效")
            val bytes = ByteArray(size).also(input::readFully)
            val header = gson.fromJson(bytes.toString(Charsets.UTF_8), TvBoxPluginReply::class.java)
            header.error?.let { throw IOException(it) }
            return Response(header, input).also { input = null }
        } catch (error: Exception) {
            val failure = asProcessError(error)
            if (failure is IOException) throw failure
            throw IOException("TVBox 插件请求失败", error)
        } finally {
            input?.close()
            request.recycle()
            reply.recycle()
        }
    }
}

class TvBoxPluginService : Service() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 28) WebView.setDataDirectorySuffix("tvbox_plugins")
        // Go-based JAR proxies share ART threads; prevent asynchronous SIGURG preemption.
        runCatching { android.system.Os.setenv("GODEBUG", "asyncpreemptoff=1", false) }
    }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val stateLock = Any()
    private class Worker(context: Context) {
        var loadedRevision = ""
        @Volatile var port = 9978
        val runtime = TvBoxSpiderRuntime(context, File(context.filesDir, "tvbox-jars"), CloudDriveStore(File(context.filesDir, "cloud-drives.json")),
            lanPortProvider = { port }, allowPluginExecution = true)
    }
    private val workers = HashMap<String, Worker>()

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != REQUEST || reply == null) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(INTERFACE)
            check(getCallingUid() == Process.myUid())
            val channel = data.readString().orEmpty()
            require(channel.matches(Regex("[a-z-]{1,32}")))
            val revision = data.readString().orEmpty()
            val requestPort = data.readInt()
            val operation = data.readString().orEmpty()
            val args = data.readString().orEmpty()
            val (read, write) = ParcelFileDescriptor.createReliablePipe()
            reply.writeNoException()
            read.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
            scope.launch { respond(write, channel, revision, requestPort, operation, args) }
            return true
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onDestroy() {
        scope.cancel()
        synchronized(stateLock) { workers.values.forEach { it.runtime.destroyAll() }; workers.clear() }
        super.onDestroy()
    }

    private fun selectConfigs(channel: String, revision: String, requestPort: Int): TvBoxSpiderRuntime = synchronized(stateLock) {
        val worker = workers.getOrPut(channel) { Worker(applicationContext) }
        val runtime = worker.runtime
        snapshotFile(this, channel).bufferedReader(Charsets.UTF_8).use { reader ->
            check(reader.readLine() == revision) { "TVBox 线路已更新，请重试" }
            worker.port = requestPort
            if (worker.loadedRevision != revision) {
                val configs = gson.fromJson(reader, Array<TvBoxConfig>::class.java).toList()
                runtime.destroyAll()
                runtime.refreshPluginState()
                runtime.activateConfigs(configs)
                worker.loadedRevision = revision
            }
        }
        runtime
    }

    private fun respond(pipe: ParcelFileDescriptor, channel: String, revision: String, requestPort: Int, operation: String, args: String) {
        val output = DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(pipe))
        try {
            var identified = false
            fun identify(plugin: String) {
                if (operation == "proxy" && !identified) {
                    output.writeUTF(plugin)
                    output.flush()
                    identified = true
                }
            }
            val result = try {
                val runtime = selectConfigs(channel, revision, requestPort)
                if (operation == "proxy") runtime.handleProxy(Json.parseObject(args).mapValues { it.value?.toString().orEmpty() }, ::identify)
                else invoke(runtime, operation, gson.fromJson(args, Array<String>::class.java))
            } catch (error: Throwable) {
                identify("")
                writeHeader(output, TvBoxPluginReply(error = (error.cause?.message ?: error.message ?: "TVBox 插件运行失败").take(500)))
                return
            }
            identify("")
            if (operation != "proxy") {
                writeHeader(output, TvBoxPluginReply())
                output.write(gson.toJson(result).toByteArray(Charsets.UTF_8))
            } else {
                val proxy = result as? Array<*>
                val body = proxy?.getOrNull(2)
                val status = (proxy?.getOrNull(0) as? Number)?.toInt() ?: 0
                val headers = (proxy?.getOrNull(3) as? Map<*, *>)?.mapNotNull { (key, value) ->
                    if (key != null && value != null) key.toString() to value.toString() else null
                }?.toMap().orEmpty()
                val bytes = when (body) {
                    is ByteArray -> body
                    is String -> body.toByteArray(Charsets.UTF_8)
                    else -> null
                }
                val responseHeaders = if (bytes == null) headers else {
                    headers.filterKeys { !it.equals("Content-Length", true) } + ("Content-Length" to bytes.size.toString())
                }
                val header = TvBoxPluginReply(status = status, mime = proxy?.getOrNull(1)?.toString().orEmpty(), headers = responseHeaders)
                when (body) {
                    is InputStream -> body.use { writeHeader(output, header); it.copyTo(output, 32 * 1024) }
                    else -> {
                        writeHeader(output, header)
                        bytes?.let(output::write)
                    }
                }
            }
        } catch (_: Exception) {
            runCatching { pipe.closeWithError("TVBox 插件响应中断") }
        } finally {
            runCatching { output.close() }
        }
    }

    private fun invoke(runtime: TvBoxSpiderRuntime, operation: String, args: Array<String>): Any? {
        if (operation == "cloud-providers") return runtime.cloudProviders(args[0]).map { it.id }
        if (operation == "cloud") {
            runtime.syncActiveSpiderCloudCredentials()
            return null
        }
        val site = runtime.activeSite(args[0]) ?: throw IOException("TVBox 线路已更新，请重试")
        return when (operation) {
            "home" -> runtime.home(site)
            "category" -> runtime.category(site, args[1], args[2].toInt())
            "search" -> runtime.search(site, args[1], args[2].toBoolean())
            "detail" -> runtime.detail(site, args[1])
            "play" -> runtime.play(site, args[1], args[2])
            "parse" -> runtime.parse(site, args[1], args[2], args[3].toInt())
            "action" -> runtime.action(site, args[1])
            "quarkWrite" -> runtime.quarkWrite(site, args[1])
            else -> throw IOException("不支持的 TVBox 插件操作")
        }
    }

    private fun writeHeader(output: DataOutputStream, header: TvBoxPluginReply) {
        val encoded = gson.toJson(header).toByteArray(Charsets.UTF_8)
        check(encoded.size <= MAX_HEADER)
        output.writeInt(encoded.size)
        output.write(encoded)
    }
}
