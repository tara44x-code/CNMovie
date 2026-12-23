
// ---------- تخطي صفحة «حمّل تطبيق سينمانا» (/mobile;oldUrl=...) بالانتقال المباشر ----------
(function () {
  if (window.top !== window) return;
  function out() {
    var p = location.pathname;
    if (!/^\/mobile/i.test(p)) return;
    var n = 0; try { n = +(sessionStorage.getItem('cnMob') || 0); } catch (e) {}
    var m = p.match(/oldUrl=([^;]+)/i);
    var dest = '/' + (m ? decodeURIComponent(m[1]).replace(/^\/+/, '') : 'home');
    if (n < 3) {
      try { sessionStorage.setItem('cnMob', String(n + 1)); } catch (e) {}
      location.replace(location.origin + dest);
    }
  }
  out();
  // الموقع يغيّر العنوان بدون تحميل جديد (SPA)
  ['pushState', 'replaceState'].forEach(function (k) {
    var o = history[k];
    history[k] = function () { var r = o.apply(this, arguments); setTimeout(out, 0); return r; };
  });
  window.addEventListener('popstate', function () { setTimeout(out, 0); });
  setInterval(function () { try { if (!/^\/mobile/i.test(location.pathname)) sessionStorage.removeItem('cnMob'); } catch (e) {} out(); }, 1500);
})();
// ---------- لقط روابط الجودات والترجمات من ردود الموقع (fetch / XHR) ----------
(function () {
  if (window.__cnHook) return;
  window.__cnHook = true;
  var M = window.__cnMedia = { v: {}, s: {}, log: [], body: {}, fail: [], eps: {} };
  function failed(u, st) { if (M.fail.length < 30) M.fail.push(st + ' ' + String(u).slice(0, 200)); }
  var RX = /https?:\/\/[^"'\s\\<>]+?\.(mp4|mkv|webm|m4v|srt|vtt|ass|ssa)(\?[^"'\s\\<>]*)?/gi;
  var curPath = location.pathname;
  function fresh() {
    if (location.pathname === curPath) return;
    curPath = location.pathname;
    M.v = {}; M.s = {}; M.body = {}; M.meta = null;  // فيلم جديد: ننسى روابط الفيلم القديم (الحلقات نخليها)
  }
  function add(u, label) {
    fresh();
    var p = u.split('?')[0].toLowerCase();
    if (/\.(srt|vtt|ass|ssa)$/.test(p)) { if (!M.s[u] || label) M.s[u] = label || M.s[u] || ''; }
    else if (/\.(mp4|mkv|webm|m4v)$/.test(p)) { if (!M.v[u] || label) M.v[u] = label || M.v[u] || ''; }
  }
  var LKEYS = ['resolution', 'quality', 'res', 'name', 'label', 'title', 'lang', 'language', 'type', 'extention', 'extension'];
  function walk(o, d) {
    if (!o || d > 12) return;
    if (Array.isArray(o)) { for (var i = 0; i < o.length; i++) walk(o[i], d + 1); return; }
    if (typeof o !== 'object') return;
    // اسم الفيلم/المسلسل من بيانات الموقع (للعنصر اللي رقمه موجود برابط الصفحة)
    var en = o.en_title || o.enTitle || o.title_en || o.en_name, ar = o.ar_title || o.arTitle || o.title_ar || o.ar_name;
    if ((typeof en === 'string' && en) || (typeof ar === 'string' && ar)) {
      var oid = String(o.nb || o.id || o.videoId || o.video_id || '');
      var here = oid.length >= 3 && location.href.indexOf(oid) !== -1;
      if (here || !M.meta) M.meta = {
        en: en || '', ar: ar || '', year: String(o.year || o.releaseYear || '').slice(0, 4),
        season: o.season || o.seasonNumber || '', ep: o.episodeNummer || o.episodeNumber || o.episode || '',
        series: String(o.kind || o.type || '').toLowerCase(), here: here,
        poster: o.imgObjUrl || o.imgMediumThumbObjUrl || o.img || o.poster || o.imgThumbObjUrl || ''
      };
    }
    // حلقات المسلسل (للتالي/السابق وتحميل الموسم)
    var eid = o.nb || o.id, en2 = o.episodeNummer || o.episodeNumber || o.episode, sn2 = o.season || o.seasonNumber;
    if (eid && en2 && sn2 && !isNaN(+en2) && !isNaN(+sn2)) M.eps[String(eid)] = { s: +sn2, e: +en2 };
    var label = '';
    for (var k = 0; k < LKEYS.length && !label; k++) {
      var x = o[LKEYS[k]];
      if ((typeof x === 'string' || typeof x === 'number') && String(x).length < 25 && String(x).indexOf('http') !== 0) label = String(x);
    }
    for (var key in o) {
      var v = o[key];
      if (typeof v === 'string' && v.indexOf('http') === 0) { RX.lastIndex = 0; if (RX.test(v)) add(v, label); }
      else if (v && typeof v === 'object') walk(v, d + 1);
    }
  }
  function looksSub(t) {
    var h = t.slice(0, 600);
    return /^\uFEFF?WEBVTT/.test(h) || h.indexOf('[Script Info]') !== -1 ||
      /\d{1,2}:\d{2}:\d{2}[,.]\d{1,3}\s*-->\s*\d{1,2}:\d{2}:\d{2}[,.]\d{1,3}/.test(h);
  }
  function scanText(t, url) {
    fresh();
    if (!t || t.length > 3000000) return;
    if (typeof t === 'string' && looksSub(t)) {
      var keys = Object.keys(M.body); if (keys.length > 8) delete M.body[keys[0]];
      M.body[String(url)] = t;
      M.s[String(url)] = M.s[String(url)] || (/[\u0600-\u06FF]/.test(t.slice(0, 4000)) ? 'عربي' : '');
      if (M.log.length < 40) M.log.push('SUBBODY ' + String(url).slice(0, 150));
      return;
    }
    try { walk(JSON.parse(t), 0); } catch (e) { var m; RX.lastIndex = 0; while ((m = RX.exec(t))) add(m[0], ''); }
    if (M.log.length < 40) M.log.push(String(url).slice(0, 160));
  }
  try {
    var of = window.fetch;
    if (of) window.fetch = function () {
      var u = arguments[0] && (arguments[0].url || arguments[0]);
      return of.apply(window, arguments).then(function (r) {
        if (!r.ok) failed(u, 'FETCH ' + r.status);
        try { var ct = (r.headers.get('content-type') || ''); if (/json|text|javascript|octet|subrip|vtt/.test(ct) || /\.(srt|vtt|ass|ssa)(\?|$)/i.test(String(u))) r.clone().text().then(function (t) { scanText(t, u); }); } catch (e) {}
        return r;
      }, function (err) { failed(u, 'FETCH ERR ' + err); throw err; });
    };
  } catch (e) {}
  try {
    var oo = XMLHttpRequest.prototype.open;
    XMLHttpRequest.prototype.open = function (m, u) {
      this.__cnUrl = u;
      this.addEventListener('error', function () { failed(this.__cnUrl, 'XHR ERR'); });
      this.addEventListener('load', function () {
        if (this.status >= 400) failed(this.__cnUrl, 'XHR ' + this.status);
        try {
          var rt = this.responseType;
          if (rt === '' || rt === 'text') scanText(this.responseText, this.__cnUrl);
          else if (rt === 'json') { walk(this.response, 0); if (M.log.length < 40) M.log.push(String(this.__cnUrl).slice(0, 160)); }
        } catch (e) {}
      });
      return oo.apply(this, arguments);
    };
  } catch (e) {}
})();


