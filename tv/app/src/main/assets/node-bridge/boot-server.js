// Android 内置启动壳：node-bridge 以 require 方式加载入口，
// 而内核 main.js 仅在 require.main === module 时自启动，故此处显式调用 main()。
const hongguo = require('./server/src/main.js');

Promise.resolve(hongguo.main([])).catch((e) => {
  console.error('[boot-server] failed: ' + (e && e.stack ? e.stack : e));
  process.exitCode = 1;
});
