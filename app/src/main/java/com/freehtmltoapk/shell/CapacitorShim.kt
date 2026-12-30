package com.freehtmltoapk.shell

/**
 * Capacitor compatibility: makes real @capacitor npm packages see a native Android platform and
 * routes their plugin calls to features the shell already has (FreeApp). Emulation only, the real
 * Capacitor Android library is not included. Style follows [CompatShim]; contract in docs/CAPACITOR.md.
 *
 * Wire protocol (Capacitor's own): @capacitor/core calls `Capacitor.nativePromise/nativeCallback`,
 * which post `{callbackId, pluginId, methodName, options}`; answers return through
 * `Capacitor.fromNative({callbackId, pluginId, methodName, success, data | error})`.
 * Kotlin ([CapacitorBridge]) answers Preferences and rejects unknown methods with UNIMPLEMENTED;
 * everything else is a handler below, keyed `H['Plugin.method']`. No `$` characters: this is a raw string.
 */
object CapacitorShim {
    const val SCRIPT = """
(function(){
  var K = window.AndroidAppCap, F = window.FreeApp;
  if (!K || !F || window.Capacitor || window.__fhtaCap) return;
  window.__fhtaCap = 1;
  var CB = {'Geolocation.watchPosition': 1}; // callback-style: answers only with events
  var w = window, callbacks = {}, nextId = Math.floor(Math.random() * 134217728), L = {}, S = {}, H = {}, active = true;
  class Ex extends Error { constructor(m, code, data){ super(m); this.message = m; this.code = code; this.data = data; } }
  var cap = w.Capacitor = { Plugins: {}, DEBUG: false, isLoggingEnabled: false, Exception: Ex };
  try { cap.PluginHeaders = JSON.parse(K.headers()); } catch (e) { cap.PluginHeaders = []; }
  cap.getPlatform = function(){ return 'android'; };
  cap.isNativePlatform = function(){ return true; };
  cap.isPluginAvailable = function(n){ return cap.PluginHeaders.some(function(h){ return h.name === n; }); };
  cap.getServerUrl = function(){ return location.origin; };
  cap.convertFileSrc = function(p){ return p; };
  cap.handleError = function(e){ console.error(e); };
  cap.logJs = function(){};
  w.androidBridge = { postMessage: function(s){ var c; try { c = JSON.parse(s); } catch (e) { return; } post(c); } };

  function post(c){
    var r = '';
    try { r = K.dispatch(JSON.stringify(c)); } catch (e) { r = JSON.stringify({callbackId: c.callbackId, pluginId: c.pluginId, methodName: c.methodName, success: false, error: {message: String(e), code: 'UNAVAILABLE'}}); }
    if (r) Promise.resolve().then(function(){ cap.fromNative(JSON.parse(r)); }); else run(c);
  }
  cap.toNative = function(plugin, method, options, stored){
    var id = '-1';
    if (stored && (typeof stored.callback === 'function' || typeof stored.resolve === 'function')) { id = String(++nextId); callbacks[id] = stored; }
    post({callbackId: id, pluginId: plugin, methodName: method, options: options || {}});
    return id;
  };
  cap.fromNative = function(r){
    var s = callbacks[r.callbackId];
    try {
      if (s) {
        if (r.error) { var e = new Ex(''); Object.keys(r.error).forEach(function(k){ e[k] = r.error[k]; }); r.error = e; }
        if (typeof s.callback === 'function') { if (r.success) s.callback(r.data); else s.callback(null, r.error); }
        else if (typeof s.resolve === 'function') { if (r.success) s.resolve(r.data); else s.reject(r.error); delete callbacks[r.callbackId]; }
      } else if (!r.success && r.error && r.callbackId !== '-1') console.warn(r.error);
      if (r.save === false) delete callbacks[r.callbackId];
    } catch (e) { console.error(e); }
  };
  cap.nativeCallback = function(p, m, o, cb){ if (typeof o === 'function') { cb = o; o = null; } return cap.toNative(p, m, o, {callback: cb}); };
  cap.nativePromise = function(p, m, o){ return new Promise(function(res, rej){ cap.toNative(p, m, o, {resolve: res, reject: rej}); }); };
  cap.withPlugin = function(){ return {}; };
  cap.addListener = function(p, ev, cb){
    var id = cap.nativeCallback(p, 'addListener', {eventName: ev}, cb);
    return {remove: function(){ cap.removeListener(p, id, ev, cb); return Promise.resolve(); }};
  };
  cap.removeListener = function(p, id, ev, cb){ cap.nativeCallback(p, 'removeListener', {callbackId: id, eventName: ev}, cb); };
  cap.createEvent = function(n, d){ var e = document.createEvent('Events'); e.initEvent(n, false, false); if (d && typeof d === 'object') for (var k in d) if (Object.prototype.hasOwnProperty.call(d, k)) e[k] = d[k]; return e; };
  cap.triggerEvent = function(n, target, d){ var e = cap.createEvent(n, d || {}); if (target === 'document') return document.dispatchEvent(e); if (target === 'window') return w.dispatchEvent(e); var t = document.querySelector(target); return t ? t.dispatchEvent(e) : false; };

  // Plugin objects for pages that use Capacitor.Plugins.X without @capacitor/core (core replaces them).
  cap.PluginHeaders.forEach(function(h){
    var P = cap.Plugins[h.name] = {};
    h.methods.forEach(function(m){
      if (m.name === 'addListener') P.addListener = function(ev, fn){ var hd = cap.addListener(h.name, ev, fn), p = Promise.resolve(hd); p.remove = hd.remove; return p; };
      else if (m.rtype === 'callback') P[m.name] = function(o, fn){ return Promise.resolve(cap.nativeCallback(h.name, m.name, o, fn)); };
      else P[m.name] = function(o){ return cap.nativePromise(h.name, m.name, o); };
    });
  });

  function reply(c, data, err, keep){
    if (c.callbackId === '-1') return;
    var r = {callbackId: c.callbackId, pluginId: c.pluginId, methodName: c.methodName, success: !err};
    if (err) r.error = {message: String(err && err.message || err), code: err && err.code}; else r.data = data === undefined ? {} : data;
    if (keep === false) r.save = false;
    cap.fromNative(r);
  }
  function run(c){
    var o = c.options || {}, key = c.pluginId + '.' + c.methodName, m = c.methodName;
    if (m === 'addListener') return addL(c, o);
    if (m === 'removeListener') { rmL(c.pluginId, o.eventName, o.callbackId); return reply(c, {}, 0, false); }
    if (m === 'removeAllListeners') { Object.keys(L[c.pluginId] || {}).forEach(function(ev){ Object.keys(L[c.pluginId][ev]).forEach(function(id){ rmL(c.pluginId, ev, id); }); }); return reply(c, {}); }
    var f = H[key];
    if (!f) return reply(c, 0, new Ex('"' + key + '()" is not implemented on android', 'UNIMPLEMENTED'));
    try { Promise.resolve(f(o, c)).then(function(d){ if (!CB[key]) reply(c, d); }, function(e){ reply(c, 0, e || 'failed'); }); } catch (e) { reply(c, 0, e); }
  }
  // Listeners stay registered by callbackId; native "addListener" never answers (like Capacitor).
  function addL(c, o){
    var p = c.pluginId, ev = o.eventName, m = ((L[p] = L[p] || {})[ev] = L[p][ev] || {});
    var first = !Object.keys(m).length; m[c.callbackId] = 1;
    if (first && S[p + '.' + ev]) S[p + '.' + ev].on();
  }
  function rmL(p, ev, id){
    var m = L[p] && L[p][ev]; if (!m || !m[id]) return;
    delete m[id]; delete callbacks[id];
    if (!Object.keys(m).length && S[p + '.' + ev]) S[p + '.' + ev].off();
  }
  function has(p, ev){ return L[p] && L[p][ev] && Object.keys(L[p][ev]).length > 0; }
  function emit(p, ev, d){
    var m = L[p] && L[p][ev]; if (!m) return;
    Object.keys(m).forEach(function(id){ cap.fromNative({callbackId: id, pluginId: p, methodName: 'addListener', success: true, data: d || {}}); });
  }
  function J(x){ if (x && x.ok === false && x.error === 'origin') throw new Ex('Native features are only available to the app\'s own pages', 'UNAVAILABLE'); return x; }
  function ps(n){ var s = F.permissionStatus(n); return s === 'granted' ? 'granted' : s === 'prompt' ? 'prompt' : 'denied'; }
  function ask(n){ return F.requestPermission(n).then(function(g){ return g ? 'granted' : 'denied'; }); }

  // ---- Haptics, Share, Clipboard, Toast, Dialog, ActionSheet
  H['Haptics.impact'] = function(o){ F.haptic({LIGHT: 'light', MEDIUM: 'tap', HEAVY: 'long'}[String(o.style || 'HEAVY').toUpperCase()] || 'tap'); };
  H['Haptics.notification'] = function(o){ F.haptic({SUCCESS: 'confirm', WARNING: 'tap', ERROR: 'reject'}[String(o.type || 'SUCCESS').toUpperCase()] || 'tap'); };
  H['Haptics.vibrate'] = function(o){ F.vibrate(o.duration || 300); };
  H['Haptics.selectionStart'] = H['Haptics.selectionEnd'] = function(){};
  H['Haptics.selectionChanged'] = function(){ F.haptic('tick'); };
  H['Share.share'] = function(o){
    var t = [o.text, o.url].filter(Boolean).join('\n');
    if (!t) throw new Ex('Must provide a URL or Message');
    F.share(t, o.title || o.dialogTitle || null); return {activityType: ''}; // the sheet cannot report dismissal
  };
  H['Share.canShare'] = function(){ return {value: true}; };
  H['Clipboard.write'] = function(o){
    var t = o.string !== undefined ? o.string : o.url;
    if (t === undefined) throw new Ex('Only text and url are supported', 'UNIMPLEMENTED');
    F.copy(String(t));
  };
  H['Clipboard.read'] = function(){ return {type: 'text/plain', value: F.paste() || ''}; };
  H['Toast.show'] = function(o){ if (o.duration === 'long' && w.AndroidApp && w.AndroidApp.toastLong) w.AndroidApp.toastLong(String(o.text)); else F.toast(String(o.text)); };
  H['Dialog.alert'] = function(o){ return F.alert(o.message, o.title); };
  H['Dialog.confirm'] = function(o){ return F.confirm(o.message, o.title, o.okButtonTitle, o.cancelButtonTitle).then(function(v){ return {value: v}; }); };
  H['ActionSheet.showActions'] = function(o){
    return F.actionSheet((o.options || []).map(function(x){ return x.title; }), o.title).then(function(i){ return {index: i}; });
  };

  // ---- Camera
  function fmt(url){ return (/^data:image\/([a-z0-9+.-]+)/i.exec(url) || [0, 'jpeg'])[1].replace('jpg', 'jpeg'); }
  function toBlobUrl(url){ return fetch(url).then(function(r){ return r.blob(); }).then(function(b){ return URL.createObjectURL(b); }); }
  function photo(url, o){
    var f = fmt(url);
    if (o.resultType === 'dataUrl') return {dataUrl: url, format: f, saved: false};
    if (o.resultType === 'base64') return {base64String: url.slice(url.indexOf(',') + 1), format: f, saved: false};
    return toBlobUrl(url).then(function(u){ return {webPath: u, format: f, saved: false}; });
  }
  function cancelled(e){ if (e && /cancel/i.test(e.message || '')) throw new Ex('User cancelled photos app'); throw e; }
  H['Camera.getPhoto'] = function(o){
    var size = Math.max(o.width || 0, o.height || 0) || 1600, q = o.quality || 90;
    function cam(){ return F.takePhoto({maxSize: size, quality: q}).then(function(d){ return d.dataUrl; }); }
    function lib(){ return F.pickFile({accept: ['image/*']}).then(function(f){ return o.width || o.height ? F.compressImage(f.dataUrl, {maxSize: size, quality: q}).then(function(d){ return d.dataUrl; }) : f.dataUrl; }); }
    var src = String(o.source || 'PROMPT').toUpperCase();
    var pick = src === 'CAMERA' ? cam() : src === 'PHOTOS' ? lib()
      : F.actionSheet([o.promptLabelPhoto || 'From Photos', o.promptLabelPicture || 'Take Picture'], o.promptLabelHeader || 'Photo').then(function(i){ if (i < 0) throw new Ex('User cancelled photos app'); return i === 0 ? lib() : cam(); });
    return pick.then(function(u){ return photo(u, o); }, cancelled);
  };
  H['Camera.pickImages'] = function(o){
    return F.pickFile({accept: ['image/*'], multiple: true}).then(function(fs){
      fs = (fs || []).slice(0, o.limit > 0 ? o.limit : 99);
      return Promise.all(fs.map(function(f){ return toBlobUrl(f.dataUrl).then(function(u){ return {webPath: u, format: fmt(f.dataUrl)}; }); }));
    }).then(function(a){ return {photos: a}; }, cancelled);
  };
  H['Camera.checkPermissions'] = function(){ return {camera: ps('camera'), photos: 'granted'}; };
  H['Camera.requestPermissions'] = function(){ return ask('camera').then(function(s){ return {camera: s, photos: 'granted'}; }); };

  // ---- Geolocation (one native watcher shared by every watchPosition call)
  function pos(d){ return {timestamp: d.time || Date.now(), coords: {latitude: d.lat, longitude: d.lng, accuracy: d.accuracy, altitude: d.altitude, speed: d.speed, heading: d.bearing}}; }
  var watches = {}, stopWatch = null;
  H['Geolocation.getCurrentPosition'] = function(o){ return F.location({maxAge: o.maximumAge || 0}).then(pos); };
  H['Geolocation.watchPosition'] = function(o, c){
    watches[c.callbackId] = 1;
    return (ps('location') === 'granted' ? Promise.resolve('granted') : ask('location')).then(function(s){
      if (s !== 'granted') { delete watches[c.callbackId]; throw new Ex('Location permission was denied'); }
      if (watches[c.callbackId] && !stopWatch) stopWatch = F.watchLocation(function(d){ Object.keys(watches).forEach(function(id){ cap.fromNative({callbackId: id, pluginId: 'Geolocation', methodName: 'watchPosition', success: true, data: pos(d)}); }); }, {interval: o.interval || 1000});
    });
  };
  H['Geolocation.clearWatch'] = function(o){
    delete watches[o.id]; delete callbacks[o.id];
    if (!Object.keys(watches).length && stopWatch) { stopWatch(); stopWatch = null; }
  };
  H['Geolocation.checkPermissions'] = function(){ var s = ps('location'); return {location: s, coarseLocation: s}; };
  H['Geolocation.requestPermissions'] = function(){ return ask('location').then(function(s){ return {location: s, coarseLocation: s}; }); };

  // ---- LocalNotifications
  var EVERY = {minute: 6e4, hour: 36e5, day: 864e5, week: 6048e5, 'two-weeks': 12096e5, month: 2592e6, year: 31536e6};
  H['LocalNotifications.schedule'] = function(o){
    var list = o.notifications || [];
    return Promise.all(list.map(function(n){
      var s = n.schedule || {}, rep = EVERY[s.every] || 0, delay = 0;
      if (s.on) throw new Ex('schedule.on is not supported; use schedule.at or schedule.every', 'UNIMPLEMENTED');
      if (s.at) delay = Math.max(0, new Date(s.at).getTime() - Date.now()); else if (rep) delay = rep;
      var id = F.scheduleNotification(n.title || '', n.body || '', delay, {id: n.id, repeatMs: rep, exact: !!s.allowWhileIdle && F.canScheduleExact()});
      return F.scheduleNotificationResult(id).then(function(r){ if (!r.ok) throw new Ex(r.error || 'Could not schedule the notification'); return {id: id}; });
    })).then(function(a){ return {notifications: a}; });
  };
  H['LocalNotifications.cancel'] = function(o){ (o.notifications || []).forEach(function(n){ F.cancelNotification(n.id); }); };
  H['LocalNotifications.getPending'] = function(){ return {notifications: (F.scheduledNotifications() || []).map(function(n){ return {id: n.id, title: n.title, body: n.body}; })}; };
  H['LocalNotifications.areEnabled'] = function(){ return {value: ps('notifications') === 'granted'}; };
  H['LocalNotifications.checkPermissions'] = function(){ return {display: ps('notifications')}; };
  H['LocalNotifications.requestPermissions'] = function(){ return ask('notifications').then(function(s){ return {display: s}; }); };

  // ---- Device, App, AppLauncher, Browser
  H['Device.getInfo'] = function(){
    var d = J(F.device()), m = /Chrome\/([\d.]+)/.exec(navigator.userAgent);
    return {name: d.model, model: d.model, platform: 'android', operatingSystem: 'android', osVersion: d.androidVersion, androidSDKVersion: d.sdkInt, manufacturer: d.manufacturer, isVirtual: false, webViewVersion: m ? m[1] : 'unknown'};
  };
  H['Device.getId'] = function(){ return {identifier: F.deviceId()}; };
  H['Device.getBatteryInfo'] = function(){ var b = J(F.battery()); return {batteryLevel: b.level / 100, isCharging: !!b.charging}; };
  H['Device.getLanguageCode'] = function(){ return {value: String(J(F.device()).language || navigator.language || 'en').split('-')[0]}; };
  H['Device.getLanguageTag'] = function(){ return {value: J(F.device()).language || navigator.language || 'en'}; };
  H['App.getInfo'] = function(){ var a = J(F.app()); return {name: a.name, id: a.packageName, build: String(a.versionCode), version: a.versionName}; };
  H['App.getState'] = function(){ return {isActive: active}; };
  H['App.getLaunchUrl'] = function(){ var u = F.launchUrl(); return u ? {url: u} : {}; };
  H['App.exitApp'] = function(){ F.exit(); };
  H['App.minimizeApp'] = function(){ F.minimize(); };
  H['App.openUrl'] = H['AppLauncher.openUrl'] = function(o){ if (!o.url) throw new Ex('url is required'); F.open(String(o.url)); return {completed: true}; };
  H['App.canOpenUrl'] = H['AppLauncher.canOpenUrl'] = function(){ return {value: true}; };
  H['Browser.open'] = function(o){ if (!/^https?:\/\//i.test(o.url || '')) throw new Ex('Browser.open needs an http(s) url'); F.open(o.url); };
  H['Browser.close'] = function(){};
  w.addEventListener('fhta:resume', function(){ active = true; emit('App', 'appStateChange', {isActive: true}); emit('App', 'resume'); });
  w.addEventListener('fhta:pause', function(){ active = false; emit('App', 'appStateChange', {isActive: false}); emit('App', 'pause'); });
  w.addEventListener('fhta:deeplink', function(e){ if (e.detail && e.detail.url) emit('App', 'appUrlOpen', {url: e.detail.url}); });
  w.addEventListener('fhta:back', function(){ emit('App', 'backButton', {canGoBack: history.length > 1}); });
  // While a backButton listener exists the page owns Back (as in Capacitor); without one the shell keeps it.
  S['App.backButton'] = {on: function(){ F.interceptBack(true); }, off: function(){ F.interceptBack(false); }};

  // ---- StatusBar, SplashScreen
  var sb = {visible: true, style: 'DEFAULT', color: '#000000', overlays: false};
  H['StatusBar.setBackgroundColor'] = function(o){ sb.color = o.color; F.statusBar(String(o.color)); };
  H['StatusBar.setStyle'] = function(o){ sb.style = o.style; }; // icon colour follows the bar colour automatically
  H['StatusBar.setOverlaysWebView'] = function(o){ sb.overlays = !!o.overlay; };
  H['StatusBar.hide'] = function(){ sb.visible = false; F.fullscreen(true); };
  H['StatusBar.show'] = function(){ sb.visible = true; F.fullscreen(false); };
  H['StatusBar.getInfo'] = function(){ return sb; };
  H['SplashScreen.show'] = H['SplashScreen.hide'] = function(){};

  // ---- Network (fhta:network plus the browser's own online/offline, de-duplicated)
  function net(){
    var on = !!F.online(), n = F.network();
    return {connected: on, connectionType: !on ? 'none' : n === 'wifi' ? 'wifi' : n === 'cellular' ? 'cellular' : 'unknown'};
  }
  var lastNet = '';
  function netChanged(){ if (!has('Network', 'networkStatusChange')) return; var s = net(), k = JSON.stringify(s); if (k !== lastNet) { lastNet = k; emit('Network', 'networkStatusChange', s); } }
  H['Network.getStatus'] = net;
  S['Network.networkStatusChange'] = {on: function(){ lastNet = JSON.stringify(net()); }, off: function(){}};
  ['fhta:network', 'online', 'offline'].forEach(function(n){ w.addEventListener(n, function(){ setTimeout(netChanged, 150); }); });

  // ---- Keyboard (show/hide + height from the visual viewport; the shell already resizes the page)
  function editable(e){ return e && (['INPUT','TEXTAREA','SELECT'].indexOf(e.tagName) >= 0 || e.isContentEditable); }
  H['Keyboard.show'] = function(){ var e = document.activeElement; if (editable(e)) { e.blur(); e.focus(); } };
  H['Keyboard.hide'] = function(){ if (!editable(document.activeElement)) throw new Ex('Can\'t close keyboard, not currently focused'); F.hideKeyboard(); document.activeElement.blur(); };
  var base = 0, kbOpen = false;
  function kb(){
    var vv = w.visualViewport, h = vv ? vv.height : w.innerHeight;
    base = Math.max(base, h);
    var open = base - h > 120, d = {keyboardHeight: Math.round(base - h)};
    if (open === kbOpen) return;
    kbOpen = open;
    if (open) { emit('Keyboard', 'keyboardWillShow', d); emit('Keyboard', 'keyboardDidShow', d); }
    else { emit('Keyboard', 'keyboardWillHide'); emit('Keyboard', 'keyboardDidHide'); }
  }
  (w.visualViewport || w).addEventListener('resize', kb);
  w.addEventListener('load', function(){ base = Math.max(base, w.visualViewport ? w.visualViewport.height : 0, w.innerHeight); });

  // ---- KeepAwake (@capacitor-community/keep-awake), InAppReview (@capacitor-community/in-app-review)
  var awake = false;
  H['KeepAwake.keepAwake'] = function(){ F.keepAwake(true); awake = true; };
  H['KeepAwake.allowSleep'] = function(){ F.keepAwake(false); awake = false; };
  H['KeepAwake.isSupported'] = function(){ return {isSupported: true}; };
  H['KeepAwake.isKeptAwake'] = function(){ return {isKeptAwake: awake}; };
  H['InAppReview.requestReview'] = function(){ return F.review().then(function(){ return {}; }, function(){ return {}; }); };

  // ---- TextToSpeech (@capacitor-community/text-to-speech); speak resolves when speaking starts, not when it ends
  H['TextToSpeech.speak'] = function(o){ if (!o.text) throw new Ex('text must be provided'); F.speak(String(o.text), o.lang || null); };
  H['TextToSpeech.stop'] = function(){ F.stopSpeaking(); };
  H['TextToSpeech.getSupportedLanguages'] = function(){ return {languages: (navigator.languages || [navigator.language]).slice()}; };
  H['TextToSpeech.getSupportedVoices'] = function(){ return {voices: []}; };
  H['TextToSpeech.isLanguageSupported'] = function(){ return {supported: true}; };
  H['TextToSpeech.openInstall'] = function(){};

  // ---- BarcodeScanner: @capacitor-mlkit/barcode-scanning (scan) and @capacitor-community/barcode-scanner (startScan)
  function cancelled(e){ return /cancel/i.test(String(e && e.message)); }
  H['BarcodeScanner.scan'] = function(o){
    return F.scanCode({formats: o.formats || []}).then(function(d){
      return {barcodes: [{rawValue: d.text, displayValue: d.text, format: d.format, valueType: 'TEXT'}]};
    }, function(e){ if (cancelled(e)) return {barcodes: []}; throw e; });
  };
  H['BarcodeScanner.isSupported'] = function(){ return {supported: true}; };
  H['BarcodeScanner.checkPermissions'] = function(){ return {camera: ps('camera')}; };
  H['BarcodeScanner.requestPermissions'] = function(){ return ask('camera').then(function(s){ return {camera: s}; }); };
  H['BarcodeScanner.isGoogleBarcodeScannerModuleAvailable'] = function(){ return {available: true}; };
  H['BarcodeScanner.installGoogleBarcodeScannerModule'] = function(){};
  H['BarcodeScanner.startScan'] = function(o){
    return F.scanCode({formats: o.targetedFormats || []}).then(function(d){ return {hasContent: true, content: d.text, format: d.format}; },
      function(e){ if (cancelled(e)) return {hasContent: false}; throw e; });
  };
  H['BarcodeScanner.stopScan'] = function(){ F.cancelScan(); };
  H['BarcodeScanner.prepare'] = H['BarcodeScanner.hideBackground'] = H['BarcodeScanner.showBackground'] = function(){};
  H['BarcodeScanner.checkPermission'] = function(){ var s = ps('camera'); return {granted: s === 'granted', denied: s === 'denied', neverAsked: s === 'prompt'}; };

  // ---- Filesystem (@capacitor/filesystem): a private store inside the app (IndexedDB), one entry per directory + path.
  // Files never leave the app (no Downloads/Documents on the phone); uris look like file:///capacitor/DATA/notes/a.txt.
  var PRE = 'file:///capacitor/', fsDb = null;
  function db(){
    return fsDb || (fsDb = new Promise(function(res, rej){
      var r = indexedDB.open('fhta-capfs', 1);
      r.onupgradeneeded = function(){ r.result.createObjectStore('f'); };
      r.onsuccess = function(){ res(r.result); };
      r.onerror = function(){ fsDb = null; rej(new Ex('Storage is not available')); };
    }));
  }
  function req(mode, f){
    return db().then(function(d){ return new Promise(function(res, rej){
      var t = d.transaction('f', mode), q = f(t.objectStore('f'));
      t.oncomplete = function(){ res(q && q.result); };
      t.onabort = t.onerror = function(){ rej(new Ex(String(t.error || 'Storage error'))); };
    }); });
  }
  function fget(k){ return req('readonly', function(s){ return s.get(k); }); }
  function fput(k, v){ return req('readwrite', function(s){ return s.put(v, k); }); }
  function fdel(k){ return req('readwrite', function(s){ return s.delete(k); }); }
  function fkeys(){ return req('readonly', function(s){ return s.getAllKeys(); }); }
  function norm(p){ return String(p || '').split('/').filter(function(x){ return x && x !== '.'; }).join('/'); }
  function fk(o, p, dir){
    p = String(p === undefined ? o.path : p || ''); dir = dir || o.directory;
    if (!dir && p.indexOf(PRE) === 0) { p = p.slice(PRE.length); dir = p.split('/')[0]; p = p.slice(dir.length); }
    return (dir || 'DATA') + ':' + norm(p);
  }
  function furi(k){ return PRE + k.replace(':', '/'); }
  function slash(k){ return k.charAt(k.length - 1) === ':' ? k : k + '/'; }
  function toB64(t){ return btoa(unescape(encodeURIComponent(t))); }
  function fromB64(b){ var s = atob(b); try { return decodeURIComponent(escape(s)); } catch (e) { return s; } }
  function size(e){ return e && e.data ? (e.b64 ? Math.floor(e.data.length * 3 / 4) : e.data.length) : 0; }
  function nofile(){ return new Ex('File does not exist'); }
  function dataOf(o){
    if (typeof Blob !== 'undefined' && o.data instanceof Blob) return new Promise(function(res){
      var r = new FileReader(); r.onload = function(){ res({data: String(r.result).split(',')[1] || '', b64: true}); }; r.readAsDataURL(o.data);
    });
    var s = String(o.data == null ? '' : o.data);
    if (!o.encoding && s.indexOf('data:') === 0) s = s.split(',')[1] || '';
    return Promise.resolve({data: s, b64: !o.encoding});
  }
  function under(k){ var d = slash(k); return fkeys().then(function(ks){ return ks.filter(function(x){ return x.indexOf(d) === 0; }).map(function(x){ return {key: x, rest: x.slice(d.length)}; }); }); }
  H['Filesystem.writeFile'] = function(o){
    var k = fk(o);
    return dataOf(o).then(function(d){ return fget(k).then(function(old){ var now = Date.now(); return fput(k, {type: 'file', data: d.data, b64: d.b64, ctime: old && old.ctime || now, mtime: now}); }); })
      .then(function(){ return {uri: furi(k)}; });
  };
  H['Filesystem.appendFile'] = function(o){
    var k = fk(o);
    return fget(k).then(function(old){ return dataOf(o).then(function(d){
      var now = Date.now(), before = old ? (old.b64 ? fromB64(old.data) : old.data) : '', add = d.b64 ? fromB64(d.data) : d.data;
      return fput(k, {type: 'file', data: before + add, b64: false, ctime: old && old.ctime || now, mtime: now});
    }); }).then(function(){ return {}; });
  };
  H['Filesystem.readFile'] = function(o){
    return fget(fk(o)).then(function(e){
      if (!e || e.type !== 'file') throw nofile();
      return {data: o.encoding ? (e.b64 ? fromB64(e.data) : e.data) : (e.b64 ? e.data : toB64(e.data))};
    });
  };
  H['Filesystem.deleteFile'] = function(o){ var k = fk(o); return fget(k).then(function(e){ if (!e) throw nofile(); return fdel(k); }).then(function(){ return {}; }); };
  H['Filesystem.mkdir'] = function(o){ var now = Date.now(); return fput(fk(o), {type: 'directory', ctime: now, mtime: now}).then(function(){ return {}; }); };
  H['Filesystem.rmdir'] = function(o){
    var k = fk(o);
    return under(k).then(function(xs){
      if (xs.length && !o.recursive) throw new Ex('Folder is not empty');
      return Promise.all(xs.map(function(x){ return fdel(x.key); })).then(function(){ return fdel(k); });
    }).then(function(){ return {}; });
  };
  H['Filesystem.readdir'] = function(o){
    var k = fk(o);
    return under(k).then(function(xs){
      var seen = {}, out = [];
      return Promise.all(xs.map(function(x){
        var name = x.rest.split('/')[0], deep = x.rest.indexOf('/') >= 0;
        if (!name || seen[name]) return 0;
        seen[name] = 1;
        var ck = slash(k) + name;
        return fget(ck).then(function(e){
          out.push({name: name, type: deep || (e && e.type === 'directory') ? 'directory' : 'file', size: size(e), mtime: e && e.mtime || 0, ctime: e && e.ctime || 0, uri: furi(ck)});
        });
      })).then(function(){ return {files: out}; });
    });
  };
  H['Filesystem.stat'] = function(o){
    var k = fk(o);
    return fget(k).then(function(e){
      if (e) return {type: e.type, size: size(e), mtime: e.mtime, ctime: e.ctime, uri: furi(k)};
      return under(k).then(function(xs){ if (!xs.length) throw nofile(); return {type: 'directory', size: 0, mtime: 0, ctime: 0, uri: furi(k)}; });
    });
  };
  H['Filesystem.getUri'] = function(o){ return {uri: furi(fk(o))}; };
  function move(o, keep){
    var a = fk(o, o.from, o.directory), b = fk(o, o.to, o.toDirectory || o.directory);
    return fget(a).then(function(e){ if (!e) throw nofile(); return fput(b, e).then(function(){ return keep ? 0 : fdel(a); }); }).then(function(){ return {uri: furi(b)}; });
  }
  H['Filesystem.rename'] = function(o){ return move(o, false).then(function(){ return {}; }); };
  H['Filesystem.copy'] = function(o){ return move(o, true); };
  H['Filesystem.checkPermissions'] = H['Filesystem.requestPermissions'] = function(){ return {publicStorage: 'granted'}; };

  // ---- CapacitorBarcodeScanner (the official @capacitor/barcode-scanner): scanBarcode → {ScanResult, format}
  H['CapacitorBarcodeScanner.scanBarcode'] = function(o){
    return F.scanCode({facing: o.cameraDirection === 2 ? 'front' : 'back'}).then(function(d){ return {ScanResult: d.text, format: o.hint === undefined ? 17 : o.hint}; },
      function(e){ if (cancelled(e)) throw new Ex('Couldn\'t scan because the process was cancelled.', 'OS-PLUG-BARC-0006'); throw e; });
  };

  // ---- ScreenOrientation (official): lock / unlock / orientation, event screenOrientationChange
  function otype(){
    var t = w.screen && w.screen.orientation && w.screen.orientation.type;
    return t || (w.innerWidth > w.innerHeight ? 'landscape-primary' : 'portrait-primary');
  }
  H['ScreenOrientation.orientation'] = function(){ return {type: otype()}; };
  H['ScreenOrientation.lock'] = function(o){
    var v = String(o.orientation || '');
    F.orientation(v === 'portrait-primary' ? 'portrait' : v === 'landscape-primary' ? 'landscape' : v === 'portrait' ? 'sensor_portrait' : v === 'landscape' ? 'sensor_landscape' : v === 'any' ? 'sensor' : '');
  };
  H['ScreenOrientation.unlock'] = function(){ F.orientation(''); };
  var lastO = '';
  function oChange(){ var t = otype(); if (t !== lastO) { lastO = t; emit('ScreenOrientation', 'screenOrientationChange', {type: t}); } }
  S['ScreenOrientation.screenOrientationChange'] = {
    on: function(){ lastO = otype(); w.addEventListener('resize', oChange); }, off: function(){ w.removeEventListener('resize', oChange); },
  };

  // ---- PrivacyScreen (official): hides the app in Recents and blocks screenshots while on
  var priv = false;
  H['PrivacyScreen.enable'] = function(){ F.secure(true); priv = true; return {success: true}; };
  H['PrivacyScreen.disable'] = function(){ F.secure(false); priv = false; return {success: true}; };
  H['PrivacyScreen.isEnabled'] = function(){ return {enabled: priv}; };

  // ---- Motion (official): accel and orientation from the WebView's own device events
  function accel(e){
    var a = e.acceleration || {}, g = e.accelerationIncludingGravity || {}, r = e.rotationRate || {};
    emit('Motion', 'accel', {acceleration: {x: a.x || 0, y: a.y || 0, z: a.z || 0}, accelerationIncludingGravity: {x: g.x || 0, y: g.y || 0, z: g.z || 0},
      rotationRate: {alpha: r.alpha || 0, beta: r.beta || 0, gamma: r.gamma || 0}, interval: e.interval || 16});
  }
  function orient(e){ emit('Motion', 'orientation', {alpha: e.alpha || 0, beta: e.beta || 0, gamma: e.gamma || 0}); }
  S['Motion.accel'] = {on: function(){ w.addEventListener('devicemotion', accel); }, off: function(){ w.removeEventListener('devicemotion', accel); }};
  S['Motion.orientation'] = {on: function(){ w.addEventListener('deviceorientation', orient); }, off: function(){ w.removeEventListener('deviceorientation', orient); }};

  // ---- InAppBrowser (official @capacitor/inappbrowser): every way of opening goes to the shell's link opener
  function openUrl(o){ if (!/^https?:\/\//i.test(o.url || '')) throw new Ex('The URL must start with http:// or https://', 'OS-PLUG-IABP-0005'); F.open(String(o.url)); }
  H['InAppBrowser.openInExternalBrowser'] = H['InAppBrowser.openInSystemBrowser'] = H['InAppBrowser.openInWebView'] = function(o){ openUrl(o); };
  H['InAppBrowser.close'] = function(){};

  // ---- ScreenReader (official): speak works; whether TalkBack is on is not known to the page, so isEnabled says false
  H['ScreenReader.isEnabled'] = function(){ return {value: false}; };
  H['ScreenReader.speak'] = function(o){ if (!o.value) throw new Ex('value must be provided'); F.speak(String(o.value), o.language || null); };

  // ---- FileViewer (official): links open in the browser; files saved with Filesystem are saved to the phone first
  var MIME = {pdf: 'application/pdf', txt: 'text/plain', csv: 'text/csv', json: 'application/json', png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg', mp4: 'video/mp4', mp3: 'audio/mpeg', html: 'text/html'};
  function viewLocal(o){
    return fget(fk({path: o.path})).then(function(e){
      if (!e || e.type !== 'file') throw new Ex('The file does not exist', 'OS-PLUG-FLVW-0004');
      var name = String(o.path).split('/').pop() || 'file', ext = name.split('.').pop().toLowerCase();
      return F.saveFile(name, MIME[ext] || 'application/octet-stream', e.b64 ? e.data : toB64(e.data));
    }).then(function(){ return {}; });
  }
  H['FileViewer.openDocumentFromUrl'] = H['FileViewer.previewMediaContentFromUrl'] = function(o){ openUrl(o); };
  H['FileViewer.openDocumentFromLocalPath'] = H['FileViewer.previewMediaContentFromLocalPath'] = viewLocal;
  H['FileViewer.openDocumentFromResources'] = H['FileViewer.previewMediaContentFromResources'] = function(o){ F.open(location.origin + '/' + String(o.path || '').replace(/^\/+/, '')); };

  // Cordova-style hooks some Ionic apps still use.
  var dAdd = document.addEventListener;
  document.addEventListener = function(n, fn){
    if (n === 'deviceready' && typeof fn === 'function') return void Promise.resolve().then(fn);
    return dAdd.apply(document, arguments);
  };
  w.cordova = w.cordova || {};
})();
"""
}
