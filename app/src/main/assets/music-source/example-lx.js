/**
 * @name 云听 LX 接口示例
 * @description 仅用于协议验证；本示例不提供任何商业歌曲音源。
 * @version 1.0.0
 */
const { EVENT_NAMES, on, send } = globalThis.lx;
on(EVENT_NAMES.request, async ({ source, action, info }) => {
  if (action !== 'musicUrl') throw new Error('此示例仅验证播放解析');
  return 'https://samplelib.com/lib/preview/mp3/sample-3s.mp3';
});
send(EVENT_NAMES.inited, { sources: {
  tx: { name: '协议验证用 QQ 搜索', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] },
} });
