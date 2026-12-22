package app.panda.tv.tvbox

/**
 * bypass（夸克网盘直读）播放页「线路」面板的其它版本文件描述。
 * 同一转存目录里除当前播放文件外的其它清晰度/版本视频（如 1080P 与 4K 高码版），
 * 由详情页在进入播放页时透传，播放页线路面板可切换。
 */
data class QuarkVersionFile(val fid: String, val label: String)
