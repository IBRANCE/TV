/**
 * P0 方言 fixture：vbox/Fongmi 短名 Spider（export default / __jsEvalReturn 形态）。
 *
 * 不联网：只验证 drpy host 的归一化（短名 → *Content、JSON 字符串、
 * detailContent 数组取首项、getProxy 别名）。
 */
var spider = {
  __jsEvalReturn() {
    return {
      home(filter) {
        return JSON.stringify({ class: [{ type_id: 'hg', type_name: '黄果' }] })
      },
      category(tid, pg) {
        return JSON.stringify({
          list: [
            {
              vod_id: '1',
              vod_name: '短剧',
              vod_pic: getProxy(true) + '&siteKey=x&url=' + encodeURIComponent('https://img/x.jpg'),
            },
          ],
          page: Number(pg) || 1,
          pagecount: 2,
        })
      },
      detail(id) {
        return JSON.stringify({
          list: [
            {
              vod_id: id,
              vod_name: '短剧',
              vod_play_from: '黄果',
              vod_play_url: '第1集$e1',
            },
          ],
        })
      },
      search(wd, quick, pg) {
        return JSON.stringify({ list: [{ vod_id: 's1', vod_name: wd }], page: Number(pg) || 1 })
      },
      play(flag, id) {
        return JSON.stringify({
          parse: 0,
          url: 'https://v/' + id,
          header: { Referer: 'https://h/' },
        })
      },
      proxy(params) {
        return [200, 'image/png', '', {}, 1]
      },
    }
  },
}
