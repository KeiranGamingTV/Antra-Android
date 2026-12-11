(function () {
  if (window.__antraHook || !window.AntraBridge) return;
  window.__antraHook = true;
  var bridge = window.AntraBridge;
  var blobs = new Map();
  var origCreate = URL.createObjectURL.bind(URL);
  var origRevoke = URL.revokeObjectURL.bind(URL);

  URL.createObjectURL = function (obj) {
    var url = origCreate(obj);
    if (obj instanceof Blob) blobs.set(url, obj);
    return url;
  };

  URL.revokeObjectURL = function (url) {
    setTimeout(function () {
      blobs.delete(url);
      origRevoke(url);
    }, 600000);
  };

  async function resolveBlob(url) {
    var known = blobs.get(url);
    if (known) return known;
    var resp = await fetch(url);
    return await resp.blob();
  }

  async function save(blob, name, mime) {
    var id = bridge.begin(name || '', blob.type || mime || '', blob.size);
    if (!id) return;
    try {
      var size = 3 * 1024 * 1024;
      for (var o = 0; o < blob.size; o += size) {
        var buf = new Uint8Array(await blob.slice(o, o + size).arrayBuffer());
        var bin = '';
        for (var i = 0; i < buf.length; i += 32768) {
          bin += String.fromCharCode.apply(null, buf.subarray(i, i + 32768));
        }
        bridge.chunk(id, btoa(bin));
      }
      bridge.finish(id);
    } catch (e) {
      bridge.fail(id, String(e));
    }
  }

  window.__antraDownloadUrl = function (url, name, mime) {
    resolveBlob(url)
      .then(function (blob) { return save(blob, name, mime); })
      .catch(function (e) { bridge.fail('', String(e)); });
  };

  function intercept(a) {
    if (!a || !a.hasAttribute || !a.hasAttribute('download')) return false;
    var href = a.href || '';
    var name = a.getAttribute('download') || '';
    if (href.indexOf('blob:') === 0) {
      window.__antraDownloadUrl(href, name, '');
      return true;
    }
    if (/^https?:/.test(href)) bridge.hint(href, name);
    return false;
  }

  var origClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    if (intercept(this)) return;
    return origClick.apply(this, arguments);
  };

  document.addEventListener('click', function (e) {
    var a = e.target && e.target.closest ? e.target.closest('a') : null;
    if (a && intercept(a)) {
      e.preventDefault();
      e.stopPropagation();
    }
  }, true);
})();