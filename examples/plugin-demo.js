/**
 * @name 示例音源
 * @description 安卓端插件运行时自检脚本（LX 兼容）
 * @version 1.0.0
 * @author SPlayer-Next
 * @homepage https://github.com/SPlayer-Dev/SPlayer-Next
 */

const { EVENT_NAMES, on, send } = globalThis.lx

const list = [
  { id: "demo-1", name: "示例歌曲一", singer: "示例歌手", album: "示例专辑", durationMs: 210000 },
  { id: "demo-2", name: "示例歌曲二", singer: "示例歌手", album: "示例专辑", durationMs: 195000 }
]

on(EVENT_NAMES.request, ({ source, action, info }) => {
  switch (action) {
    case "musicSearch": {
      const keyword = (info && info.keyword) || ""
      return Promise.resolve({
        list: list.map((item) => ({ ...item, name: keyword ? `${item.name} - ${keyword}` : item.name })),
        total: list.length,
        hasMore: false
      })
    }
    case "musicUrl":
      return Promise.resolve({ url: "https://example.com/demo.mp3", quality: "320k" })
    case "musicLyric":
      return Promise.resolve({ lyric: "[00:00.00]示例歌词\n[00:05.00]安卓端插件运行时" })
    case "musicPic":
      return Promise.resolve({ url: "https://example.com/demo.jpg" })
    default:
      return Promise.resolve({})
  }
})

send(EVENT_NAMES.inited, {
  status: true,
  sources: {
    demo: {
      name: "示例音源",
      actions: ["musicSearch", "musicUrl", "musicLyric", "musicPic"],
      qualitys: ["128k", "320k"]
    }
  }
})
