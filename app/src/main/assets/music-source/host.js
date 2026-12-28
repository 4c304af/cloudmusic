/* CloudMusic JS source host. Protocol references:
 * https://lxmusic.toside.cn/desktop/custom-source
 * https://musicfree.catcat.work/plugin/protocol.html
 * This host intentionally exposes no Android, account, cookie-store or file APIs.
 */
(function () {
  'use strict';
  const native = globalThis.__sourceNative;
  const pending = new Map();
  let sequence = 0;
  let plugin = null;
  let lxHandler = null;
  let lxInit = null;
  let initialized = false;
  let info = {};
  const parseJson = (text) => { try { return JSON.parse(text); } catch (_) { return text; } };
  const stringifyError = (error) => String(error && error.message || error || '音源运行失败').slice(0, 300);
  const complete = (id, ok, value) => {
    try { native.complete(String(id), JSON.stringify(ok ? { ok: true, value: value === undefined ? null : value } : { ok: false, error: stringifyError(value) })); }
    catch (error) { native.complete(String(id), JSON.stringify({ ok: false, error: '音源返回了无法保存的数据：' + stringifyError(error) })); }
  };
  const bytesToBase64 = (value) => btoa(Array.from(value, n => String.fromCharCode(n)).join(''));
  const base64ToBytes = (value) => Uint8Array.from(atob(value), c => c.charCodeAt(0));

  class SourceBuffer extends Uint8Array {
    static from(value, encoding) {
      if (value && value.words && typeof value.sigBytes === 'number') {
        const bytes = new Uint8Array(value.sigBytes);
        for (let i = 0; i < bytes.length; i++) bytes[i] = value.words[i >>> 2] >>> (24 - i % 4 * 8) & 255;
        return new SourceBuffer(bytes);
      }
      if (value instanceof ArrayBuffer) return new SourceBuffer(new Uint8Array(value));
      if (ArrayBuffer.isView(value) || Array.isArray(value)) return new SourceBuffer(value);
      if (value && value.type === 'Buffer' && Array.isArray(value.data)) return new SourceBuffer(value.data);
      const text = String(value == null ? '' : value);
      if (encoding === 'base64') return new SourceBuffer(base64ToBytes(text));
      if (encoding === 'hex') {
        if (text.length % 2 || !/^[a-f\d]*$/i.test(text)) throw new Error('无效的 hex 数据');
        return new SourceBuffer(text.match(/../g)?.map(n => parseInt(n, 16)) || []);
      }
      if (encoding === 'binary' || encoding === 'latin1') return new SourceBuffer(Array.from(text, c => c.charCodeAt(0) & 255));
      return new SourceBuffer(new TextEncoder().encode(text));
    }
    static alloc(size) { return new SourceBuffer(size); }
    static isBuffer(value) { return value instanceof SourceBuffer; }
    static concat(values) {
      const result = new SourceBuffer(values.reduce((sum, value) => sum + value.length, 0));
      let offset = 0;
      values.forEach(value => { result.set(value, offset); offset += value.length; });
      return result;
    }
    toString(encoding) {
      if (encoding === 'base64') return bytesToBase64(this);
      if (encoding === 'hex') return Array.from(this, n => n.toString(16).padStart(2, '0')).join('');
      if (encoding === 'binary' || encoding === 'latin1') return Array.from(this, n => String.fromCharCode(n)).join('');
      return new TextDecoder().decode(this);
    }
    toJSON() { return { type: 'Buffer', data: Array.from(this) }; }
  }
  globalThis.Buffer = SourceBuffer;

  function requestNative(url, options) {
    options = options || {};
    const key = String(++sequence);
    const headers = Object.assign({}, options.headers || {});
    let body = options.body;
    if (options.form) {
      body = new URLSearchParams(options.form).toString();
      headers['Content-Type'] = 'application/x-www-form-urlencoded';
    } else if (options.formData) {
      throw new Error('当前音源不支持 multipart/form-data，请使用普通 JSON 或表单请求');
    }
    if (body != null && typeof body !== 'string') {
      body = JSON.stringify(body);
      if (!Object.keys(headers).some(name => name.toLowerCase() === 'content-type')) headers['Content-Type'] = 'application/json';
    }
    const payload = { url: String(url), method: options.method || (body != null ? 'POST' : 'GET'), headers,
      body: body || '', timeout: options.timeout || 15000 };
    let rejectRequest;
    const promise = new Promise((resolve, reject) => {
      rejectRequest = reject;
      pending.set(key, { resolve, reject });
      native.request(key, JSON.stringify(payload));
    });
    return { promise, cancel() { pending.delete(key); native.cancel(key); rejectRequest(new Error('音源请求已取消')); } };
  }

  globalThis.__cloudNetwork = (key, encoded) => {
    const handlers = pending.get(String(key));
    if (!handlers) return;
    pending.delete(String(key));
    try {
      const response = JSON.parse(encoded);
      if (!response.ok) throw new Error(response.error || '音源网络请求失败');
      handlers.resolve(response.value);
    } catch (error) { handlers.reject(error); }
  };

  globalThis.fetch = (url, options) => {
    const operation = requestNative(url, options);
    if (options?.signal) {
      if (options.signal.aborted) operation.cancel();
      else options.signal.addEventListener('abort', () => operation.cancel(), { once: true });
    }
    return operation.promise.then(response => ({
      ok: response.status >= 200 && response.status < 300,
      status: response.status, statusText: String(response.status), url: response.url,
      headers: new Headers(response.headers),
      text: async () => response.body,
      json: async () => JSON.parse(response.body),
      arrayBuffer: async () => base64ToBytes(response.base64).buffer,
    }));
  };

  function axiosRequest(input, extra) {
    const config = typeof input === 'string' ? Object.assign({}, extra || {}, { url: input }) : Object.assign({}, input || {});
    const options = Object.assign({}, axios.defaults, config, { headers: Object.assign({}, axios.defaults.headers, config.headers) });
    let url = options.url || '';
    if (options.baseURL && !/^https?:/i.test(url)) url = options.baseURL.replace(/\/$/, '') + '/' + url.replace(/^\//, '');
    if (options.params) {
      const params = new URLSearchParams();
      Object.entries(options.params).forEach(([key, value]) => {
        if (value != null) Array.isArray(value) ? value.forEach(v => params.append(key, v)) : params.append(key, value);
      });
      url += (url.includes('?') ? '&' : '?') + params.toString();
    }
    return requestNative(url, { method: options.method || 'GET', headers: options.headers, body: options.data, timeout: options.timeout }).promise.then(result => {
      let data = options.responseType === 'arraybuffer' ? base64ToBytes(result.base64).buffer
        : options.responseType === 'text' ? result.body : parseJson(result.body);
      const response = { data, status: result.status, statusText: String(result.status), headers: result.headers, config: options };
      const valid = typeof options.validateStatus === 'function' ? options.validateStatus(result.status) : result.status >= 200 && result.status < 300;
      if (!valid) { const error = new Error('音源 HTTP ' + result.status); error.response = response; throw error; }
      return response;
    });
  }
  function makeAxios(defaults) {
    const instance = (input, extra) => {
      const config = typeof input === 'string' ? Object.assign({}, extra || {}, { url: input }) : Object.assign({}, input || {});
      config.headers = Object.assign({}, instance.defaults.headers, config.headers);
      return axiosRequest(Object.assign({}, instance.defaults, config));
    };
    instance.defaults = Object.assign({ headers: {} }, defaults || {});
    instance.request = instance;
    ['get', 'delete', 'head', 'options'].forEach(method => instance[method] = (url, config) => instance(Object.assign({}, config || {}, { url, method: method.toUpperCase() })));
    ['post', 'put', 'patch'].forEach(method => instance[method] = (url, data, config) => instance(Object.assign({}, config || {}, { url, data, method: method.toUpperCase() })));
    instance.create = config => makeAxios(Object.assign({}, instance.defaults, config || {}));
    instance.isAxiosError = error => !!error?.response;
    instance.default = instance;
    return instance;
  }
  const axios = makeAxios({ headers: {} });
  const qs = {
    stringify: value => new URLSearchParams(value || {}).toString(),
    parse: value => Object.fromEntries(new URLSearchParams(value)),
  };
  const require = name => {
    if (name === 'axios') return axios;
    if (name === 'crypto-js') return globalThis.CryptoJS;
    if (name === 'qs' || name === 'querystring') return qs;
    if (name === 'buffer') return { Buffer: SourceBuffer };
    if (name === 'crypto-js/md5') return CryptoJS.MD5;
    if (name === 'crypto-js/sha256') return CryptoJS.SHA256;
    if (name === 'crypto-js/enc-base64') return CryptoJS.enc.Base64;
    if (name === 'crypto-js/enc-utf8') return CryptoJS.enc.Utf8;
    throw new Error('暂不支持该脚本依赖：' + name + '；请使用已将依赖打包的 JS 文件');
  };

  function lxRequest(url, options, callback) {
    if (typeof options === 'function') { callback = options; options = {}; }
    options = options || {};
    const operation = requestNative(url, options);
    operation.promise.then(result => {
      const body = options.json === false ? result.body : parseJson(result.body);
      const response = { statusCode: result.status, status: result.status, headers: result.headers, body };
      callback(null, response, body);
    }, error => callback(error, null, null));
    return () => operation.cancel();
  }
  const wordArray = value => CryptoJS.lib.WordArray.create(SourceBuffer.from(value));
  const lxCrypto = {
    md5: value => CryptoJS.MD5(typeof value === 'string' ? value : wordArray(value)).toString(),
    randomBytes: size => SourceBuffer.from(native.crypto('random', String(size), ''), 'base64'),
    aesEncrypt(value, mode, key, iv) {
      const config = { mode: /ecb/i.test(mode) ? CryptoJS.mode.ECB : CryptoJS.mode.CBC, padding: CryptoJS.pad.Pkcs7 };
      if (iv) config.iv = wordArray(iv);
      return SourceBuffer.from(CryptoJS.AES.encrypt(wordArray(value), wordArray(key), config).ciphertext);
    },
    rsaEncrypt(value, key) {
      const result = native.crypto('rsa', SourceBuffer.from(value).toString('base64'), String(key));
      if (!result) throw new Error('RSA 加密失败：当前支持 X.509 公钥与 PKCS1Padding');
      return SourceBuffer.from(result, 'base64');
    },
  };
  async function compression(value, kind) {
    const Stream = kind === 'deflate' ? globalThis.CompressionStream : globalThis.DecompressionStream;
    if (!Stream) throw new Error('当前 Android WebView 不支持 zlib，请更新 WebView');
    const writer = new Stream('deflate');
    const pipe = new Blob([SourceBuffer.from(value)]).stream().pipeThrough(writer);
    return new SourceBuffer(await new Response(pipe).arrayBuffer());
  }

  globalThis.lx = Object.freeze({
    version: '2.0.0', env: 'mobile', get currentScriptInfo() { return info; },
    EVENT_NAMES: Object.freeze({ inited: 'inited', request: 'request', updateAlert: 'updateAlert' }),
    request: lxRequest,
    on(event, handler) {
      if (event !== 'request' || typeof handler !== 'function') throw new Error('不支持的 LX 事件');
      lxHandler = handler;
    },
    send(event, data) {
      if (event === 'inited') {
        if (!data?.sources || typeof data.sources !== 'object') throw new Error('LX 音源未声明 sources');
        lxInit = data;
      }
      return Promise.resolve();
    },
    utils: Object.freeze({
      buffer: { from: SourceBuffer.from, bufToString: (value, encoding) => SourceBuffer.from(value).toString(encoding) },
      crypto: lxCrypto,
      zlib: { inflate: value => compression(value, 'inflate'), deflate: value => compression(value, 'deflate') },
    }),
  });
  globalThis.env = Object.freeze({ getUserVariables: () => ({}), appVersion: '1.0.0', os: 'android', pluginCache: Object.freeze({}) });

  function metadata() {
    if (lxInit && lxHandler) {
      const sources = Object.keys(lxInit.sources).filter(key => {
        const source = lxInit.sources[key];
        return source && Array.isArray(source.actions) && source.actions.includes('musicUrl');
      });
      if (!sources.length) throw new Error('LX 音源没有可用的播放解析来源');
      const lyricSources = Object.keys(lxInit.sources).filter(key => lxInit.sources[key]?.actions?.includes('lyric'));
      return { name: info.name || 'LX 音源', format: 'LX', detail: 'LX · ' + sources.join(' / '),
        sources, search: typeof plugin?.search === 'function', lyric: !!lyricSources.length, lyricSources };
    }
    if (!plugin || typeof plugin !== 'object' || !['search', 'getMediaSource', 'getLyric'].some(key => typeof plugin[key] === 'function')) {
      throw new Error('不是可识别的 JS 音源：需要 MusicFree module.exports 或 LX 初始化接口');
    }
    const methods = [];
    if (typeof plugin.search === 'function') methods.push('搜索');
    if (typeof plugin.getMediaSource === 'function') methods.push('播放');
    if (typeof plugin.getLyric === 'function') methods.push('歌词');
    return { name: plugin.platform || plugin.name || info.name || 'JS 音源', format: 'MusicFree',
      detail: 'MusicFree · ' + methods.join(' / '), sources: [], search: typeof plugin.search === 'function', lyric: typeof plugin.getLyric === 'function' };
  }

  globalThis.__cloudLoad = async (encoded, scriptInfo) => {
    if (initialized) return;
    initialized = true;
    try {
      info = JSON.parse(scriptInfo);
      const source = new TextDecoder().decode(base64ToBytes(encoded));
      info.rawScript = source;
      const module = { exports: {} };
      const execute = new Function('module', 'exports', 'require', source + '\n//# sourceURL=imported-music-source.js');
      execute(module, module.exports, require);
      plugin = module.exports?.default || module.exports;
      // LX permits asynchronous initialization, commonly waiting for a bootstrap request.
      if (!lxInit && (!plugin || !Object.keys(plugin).length)) {
        const deadline = Date.now() + 18000;
        while (!lxInit && Date.now() < deadline) await new Promise(resolve => setTimeout(resolve, 25));
      }
      complete('init', true, metadata());
    } catch (error) { complete('init', false, error); }
  };

  globalThis.__cloudCall = async (id, method, args) => {
    try {
      if (method === 'lx') {
        const [source, action, input] = args;
        const declared = lxInit?.sources?.[source];
        if (!declared?.actions?.includes(action) || typeof lxHandler !== 'function') throw new Error('音源不支持这个平台或操作');
        const argument = Object.assign({}, input);
        if (action === 'musicUrl') {
          const qualities = declared.qualitys || declared.qualities || [];
          if (source === 'local') argument.type = null;
          else if (qualities.length && !qualities.includes(argument.type)) {
            const order = ['320k', '128k', 'flac', 'flac24bit'];
            argument.type = order.find(quality => qualities.includes(quality)) || qualities[0];
          }
        }
        complete(id, true, await lxHandler({ source, action, info: argument }));
      } else if (typeof plugin?.[method] === 'function') {
        complete(id, true, await plugin[method].apply(plugin, args));
      } else if (method === 'getMediaSource') {
        const [item, quality] = args;
        complete(id, true, item.qualities?.[quality] || (item.url ? { url: item.url } : null));
      } else if (method === 'getLyric') {
        complete(id, true, args[0]?.lyric || null);
      } else throw new Error('该 JS 音源未提供搜索功能');
    } catch (error) { complete(id, false, error); }
  };
})();
