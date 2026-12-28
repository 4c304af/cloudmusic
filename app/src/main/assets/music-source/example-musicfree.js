/**
 * @name 云听 JS 接口示例
 * @description 独立的 MusicFree 格式接口示例；搜索“示例”后可播放公开测试音频。
 * @version 1.0.0
 * The sample audio is a public 3-second test asset, not a commercial song.
 */
module.exports = {
  platform: '云听 JS 接口示例',
  version: '1.0.0',
  async search(query, page, type) {
    if (type !== 'music') return { data: [], isEnd: true };
    const item = { id: 'sample-three-seconds', title: '三秒音频示例', artist: '云听接口验证', album: 'JS 音源示例', artwork: '' };
    return { data: query.trim() ? [item] : [], isEnd: true };
  },
  async getMediaSource(item, quality) {
    return { url: 'https://samplelib.com/lib/preview/mp3/sample-3s.mp3' };
  },
  async getLyric(item) {
    return { rawLrc: '[00:00.000]JS 音源已连接\n[00:01.000]搜索、播放与歌词接口\n[00:02.000]示例结束',
      translation: '[00:00.000]JavaScript source connected\n[00:01.000]Search, playback and lyrics\n[00:02.000]End of sample' };
  },
};
