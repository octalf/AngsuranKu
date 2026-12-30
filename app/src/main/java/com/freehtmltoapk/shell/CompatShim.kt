package com.freehtmltoapk.shell

/**
 * Interoperability layer: exposes the `window.AndroidAPI` call names used by other HTML-to-APK
 * tools (method names only; implemented on top of FreeApp) so existing pages migrate without edits.
 * Results are delivered as `window.onAndroidEvent(name, payload)` and a same-named window event.
 * Every failure payload keeps the caller's callbackId, and ad / download / location events are
 * re-emitted under the names those pages listen for.
 */
object CompatShim {
    const val SCRIPT = """
(function(){
  var F = window.FreeApp; if (!F || window.AndroidAPI) return;
  function ev(name, payload){
    try { if (typeof window.onAndroidEvent === 'function') window.onAndroidEvent(name, payload); } catch(e){ console.error(e); }
    window.dispatchEvent(new CustomEvent(name, {detail: payload}));
  }
  function msg(e){ return String(e && e.message || e); }
  // cb: callbackId echoed in success AND failure payloads so pages can route both.
  function wrap(p, name, map, cb){
    p.then(function(d){ var o = map ? map(d) : d; if (o && typeof o === 'object' && cb !== undefined && o.callbackId === undefined) o.callbackId = cb; ev(name, o); },
           function(e){ var o = {success:false, error: msg(e)}; if (cb !== undefined) o.callbackId = cb; ev(name, o); });
  }
  // Exact Android permission names map to our groups; anything else is passed through unchanged.
  var PERM = {
    'android.permission.camera': 'camera', 'camera': 'camera',
    'android.permission.record_audio': 'microphone', 'microphone': 'microphone', 'audio': 'microphone', 'record_audio': 'microphone',
    'android.permission.access_fine_location': 'location', 'android.permission.access_coarse_location': 'location', 'location': 'location',
    'android.permission.post_notifications': 'notifications', 'notifications': 'notifications', 'notification': 'notifications',
    'android.permission.activity_recognition': 'activity', 'activity': 'activity', 'activity_recognition': 'activity'
  };
  var perm = function(p){ return PERM[String(p).toLowerCase()] || p; };
  var sensorStops = {};
  var A = window.AndroidAPI = {
    showToast: function(m){ F.toast(m); },
    vibrate: function(ms){ F.vibrate(ms); },
    vibratePattern: function(p, repeat){
      var arr; try { arr = typeof p === 'string' ? JSON.parse(p) : p; } catch(e){ ev('vibrateResult', {success:false, error:'invalid pattern'}); return; }
      var ok = F.vibrate(arr, typeof repeat === 'number' ? repeat : -1);
      ev('vibrateResult', ok ? {success:true} : {success:false, error:'vibration unavailable'});
    },
    cancelVibrate: function(){ F.cancelVibrate && F.cancelVibrate(); },
    setTorch: function(on){ ev('torchResult', {success: F.torch(!!on), enabled: !!on}); },
    showNotification: function(t, m, big){
      F.notify(t, m, {bigText: big}).then(function(r){ ev('notificationResult', r.ok ? {success:true, id:r.id} : {success:false, id:r.id, error:r.error}); });
    },
    cancelNotification: function(id){ F.cancelNotification(id); ev('notificationResult', {success:true, id:id, cancelled:true}); },
    cancelAllNotifications: function(){ F.cancelAllNotifications && F.cancelAllNotifications(); ev('notificationResult', {success:true}); },
    requestNotificationPermission: function(cb){ wrap(F.requestPermission('notifications'), 'permissionResult', function(g){ return {callbackId: cb, permission: 'notifications', granted: g}; }, cb); },
    scheduleNotification: function(id, t, m, delay, repeat){
      var exact = F.canScheduleExact();
      var nid = F.scheduleNotification(t, m, delay, {id: id, repeatMs: repeat || 0, exact: exact});
      F.scheduleNotificationResult(nid).then(function(r){
        if (!r.ok) { ev('scheduledNotificationResult', {success:false, id:nid, error:r.error}); return; }
        var o = {success:true, id:nid, exact: r.mode === 'exact', triggerAt: Date.now() + (delay || 0)};
        if (r.warning) o.warning = r.warning;
        ev('scheduledNotificationResult', o);
      });
    },
    cancelScheduledNotification: function(id){ F.cancelNotification(id); ev('scheduledNotificationResult', {success:true, id:id, cancelled:true}); },
    canScheduleExactAlarms: function(){ return F.canScheduleExact(); },
    openExactAlarmSettings: function(){ F.openExactAlarmSettings(); },
    openNotificationSettings: function(){ F.systemSettings('notifications'); },
    openAppSettings: function(){ F.openSettings(); },
    getLaunchDeepLink: function(){ return F.launchUrl(); },
    getDeviceInfo: function(){ return JSON.stringify(F.device()); },
    getAppInfo: function(){ var a = F.app(); a.appName = a.name; a.isPro = true; a.deviceSdk = F.device().sdkInt; return JSON.stringify(a); },
    getBatteryLevel: function(){ var b = F.battery(); return b && b.level !== undefined ? b.level : -1; },
    hasPermission: function(p){ return F.hasPermission(perm(p)); },
    requestPermission: function(p, cb){ wrap(F.requestPermission(perm(p)), 'permissionResult', function(g){ return {callbackId: cb, permission: p, granted: g}; }, cb); },
    // Results come back keyed by the exact names the page asked for.
    requestPermissions: function(json, cb){
      var list; try { list = typeof json === 'string' ? JSON.parse(json) : json; } catch(e){ ev('permissionsResult', {callbackId: cb, success:false, error:'invalid list'}); return; }
      wrap(F.requestPermissions(list.map(perm)), 'permissionsResult', function(r){
        var out = {}; list.forEach(function(n){ out[n] = !!r[perm(n)]; }); return {callbackId: cb, results: out};
      }, cb);
    },
    shouldShowRequestPermissionRationale: function(p){ return window.AndroidApp ? AndroidApp.shouldShowRationale(perm(p)) : false; },
    getScreenBrightness: function(){ return F.systemBrightness(); },
    setScreenBrightness: function(v){ F.brightness(v); ev('screenSettingResult', {success:true}); },
    keepScreenOn: function(on){ F.keepAwake(on); ev('screenSettingResult', {success:true}); },
    isOnline: function(){ return F.online(); },
    getNetworkType: function(){ return F.network(); },
    getLocation: function(cb){ wrap(F.location(), 'locationResult', function(d){ d.callbackId = cb; d.success = true; return d; }, cb); },
    startLocationUpdates: function(cb){
      if (sensorStops.__loc) sensorStops.__loc();
      // Status changes (started / paused / resumed) and errors are forwarded, not just fixes.
      var h = function(e){ var d = e.detail || {}; if (d.lat !== undefined) return;
        if (d.ok === false) ev('locationUpdate', {callbackId: cb, success:false, error: d.error});
        else if (d.status) ev('locationUpdate', {callbackId: cb, success:true, status: d.status}); };
      window.addEventListener('fhta:locationUpdate', h);
      var stop = F.watchLocation(function(d){ d.callbackId = cb; d.success = true; ev('locationUpdate', d); });
      sensorStops.__loc = function(){ window.removeEventListener('fhta:locationUpdate', h); stop(); };
    },
    stopLocationUpdates: function(){ if (sensorStops.__loc) { sensorStops.__loc(); delete sensorStops.__loc; ev('locationUpdate', {success:true, status:'stopped'}); } },
    getAddress: function(lat, lng, cb){ wrap(F.address(lat, lng), 'addressResult', function(d){ d.callbackId = cb; d.success = true; return d; }, cb); },
    capturePhoto: function(cb, facing){ wrap(F.takePhoto({facing: facing || 'back'}), 'cameraResult', function(d){ return {callbackId: cb, success: true, base64: d.dataUrl, width: d.width, height: d.height, facing: d.facing}; }, cb); },
    startCameraPreview: function(facing){ wrap(F.camera.start({facing: facing || 'back'}), 'cameraPreviewResult', function(d){ return {success: true, started: true, facing: d.facing}; }); },
    stopCameraPreview: function(){ F.camera.stop(); ev('cameraPreviewResult', {success: true, started: false}); },
    scanQRCode: function(cb){ wrap(F.scanCode(), 'scanResult', function(d){ return {callbackId: cb, success: true, text: d.text, format: d.format}; }, cb); },
    requestReview: function(){ wrap(F.review(), 'reviewResult', function(d){ return {success: true, shown: d.shown}; }); },
    compressImage: function(data, w, q, cb){ wrap(F.compressImage(data, {maxSize: w, quality: q}), 'imageCompressResult', function(d){
      return {callbackId: cb, success:true, base64: d.dataUrl, width: d.width, height: d.height, w: d.width, h: d.height, bytes: d.bytes}; }, cb); },
    startAudioRecording: function(fileName){ wrap(F.recordAudio.start({fileName: fileName || ''}), 'audioRecordingStartResult', function(d){ return {success:true, status: d.status, fileName: fileName || ''}; }); },
    stopAudioRecording: function(cb){ wrap(F.recordAudio.stop(), 'audioRecordingResult', function(d){
      return {callbackId: cb, success:true, base64: d.dataUrl, size: d.bytes, mime: d.mime, path: d.path, fileName: d.fileName, interrupted: !!d.interrupted}; }, cb); },
    getAudioFileBase64: function(fileName, cb){ wrap(F.recordAudio.read(fileName), 'audioFileResult', function(d){
      return {callbackId: cb, success:true, base64: d.dataUrl, size: d.bytes, mime: d.mime, path: d.path, fileName: d.fileName}; }, cb); },
    copyToClipboard: function(t){ F.copy(t); },
    pasteFromClipboard: function(){ return F.paste(); },
    shareText: function(t){ F.share(t); ev('shareResult', {success:true}); },
    shareFileFromBase64: function(name, data, mime){ ev('shareResult', {success: F.shareFile(name, mime, data)}); },
    shareFile: function(path, mime){ ev('shareResult', {success: F.shareFile(String(path).split('/').pop(), mime || '')}); },
    printPage: function(){ F.print(); ev('printResult', {success:true}); },
    pickFile: function(mime, cb){ wrap(F.pickFile({accept: [mime || '*/*']}), 'filePicked', function(f){ return {callbackId: cb, success:true, name: f.name, mimeType: f.mime, base64: f.dataUrl, size: f.size}; }, cb); },
    writeFile: function(name, content, mime, cb){ wrap(F.saveAs(name, mime, content), 'fileWritten', function(d){ d.callbackId = cb; d.success = true; return d; }, cb); },
    readAppFile: function(n){ return F.fs.read(n); },
    writeAppFile: function(n, c){ return F.fs.write(n, c); },
    deleteAppFile: function(n){ return F.fs.remove(n); },
    listAppFiles: function(){ return JSON.stringify(F.fs.list()); },
    saveToGallery: function(name, data, cb){ wrap(F.saveToGallery(data, name), 'gallerySaveResult', function(d){ d.callbackId = cb; d.success = true; return d; }, cb); },
    startSensor: function(type, cb){
      var t = {stepCounter:'steps', orientation:'rotation'}[type] || type;
      if (sensorStops[type]) sensorStops[type]();
      var stop = F.sensors.start(t, function(d){ ev('sensorData', {callbackId: cb, sensor: type, values: d.values, timestamp: d.t, accuracy: d.accuracy}); });
      if (stop) sensorStops[type] = stop; else ev('sensorError', {callbackId: cb, sensor: type, error: 'unavailable'});
    },
    stopSensor: function(type){ if (sensorStops[type]) { sensorStops[type](); delete sensorStops[type]; } },
    stopAllSensors: function(){ Object.keys(sensorStops).forEach(function(k){ if (k !== '__loc') { sensorStops[k](); delete sensorStops[k]; } }); },
    httpGet: function(url, cb){ wrap(F.http({url: url}), 'httpResult', function(r){ return {callbackId: cb, success: r.ok, status: r.status, body: r.body}; }, cb); },
    // Our downloads report through fhta:saved (below); these only start the save.
    downloadDataUri: function(uri, name, mime){ F.saveFile(name, mime, uri).then(function(ok){ if (!ok) ev('downloadResult', {success:false, fileName: name}); }, function(e){ ev('downloadResult', {success:false, fileName:name, error: msg(e)}); }); },
    downloadBlobUrl: function(url, name, mime){ fetch(url).then(function(r){ return r.blob(); }).then(function(b){ return F.saveFile(name, mime || b.type, b); })
      .then(function(ok){ if (!ok) ev('downloadResult', {success:false, fileName:name}); }, function(e){ ev('blobDownloadError', {error: msg(e)}); }); },
    // Their interceptor callbacks; our interceptor reports by itself, so these only forward.
    onBlobDownloaded: function(name){ ev('downloadResult', {success:true, fileName: name}); },
    onBlobDownloadError: function(e){ ev('blobDownloadError', {error: String(e)}); }
  };
  window.addEventListener('fhta:saved', function(e){ var d = e.detail || {}; ev('downloadResult', {success: !!d.ok, fileName: d.name, location: d.location}); });

  // ---- ads: always defined, so pages calling them in a build without ads never throw.
  var ADS = !!F.ads;
  ['Interstitial','Rewarded','Banner'].forEach(function(k){
    A['adsLoad' + k] = A['load' + k + 'Ad'] = function(unit, pos){
      if (ADS) F.ads['load' + k](unit, pos); else ev('adFailedToLoad', {adType: k.toLowerCase(), type: k.toLowerCase(), error: 'ads_disabled'});
    };
    A['is' + k + 'AdLoaded'] = function(){ return ADS ? F.ads['is' + k + 'Loaded']() : false; };
  });
  A.adsShowInterstitial = A.showInterstitialAd = function(){ if (ADS) F.ads.showInterstitial(); else ev('adFailedToShow', {adType:'interstitial', type:'interstitial', error:'ads_disabled'}); };
  A.adsShowRewarded = A.showRewardedAd = function(cbName){
    if (!ADS) { ev('adFailedToShow', {adType:'rewarded', type:'rewarded', error:'ads_disabled'}); return; }
    F.ads.showRewarded().then(function(r){ if (cbName && typeof window[cbName] === 'function') window[cbName](r.amount, r.type); }, function(){ /* reported via fhta:reward below */ });
  };
  A.adsShowBanner = A.showBannerAd = function(pos){ if (ADS) F.ads.showBanner(pos); };
  A.adsHideBanner = A.hideBannerAd = function(){ if (ADS) F.ads.hideBanner(); };
  A.adsInitialize = function(){ ev('adResult', {enabled: ADS}); };
  // fhta:ads / fhta:reward -> the event names their pages listen for.
  var MAP = {
    bannerLoaded: ['adLoaded', 'banner'], bannerFailed: ['adFailedToLoad', 'banner'], bannerClicked: ['adClicked', 'banner'],
    interstitialLoaded: ['adLoaded', 'interstitial'], interstitialFailed: ['adFailedToLoad', 'interstitial'],
    interstitialShowFailed: ['adFailedToShow', 'interstitial'], interstitialNotReady: ['adFailedToShow', 'interstitial'],
    interstitialSkipped: ['adSkipped', 'interstitial'], interstitialShown: ['adShowedFullScreenContent', 'interstitial'],
    interstitialDismissed: ['adDismissed', 'interstitial'],
    rewardedLoaded: ['adLoaded', 'rewarded'], rewardedFailed: ['adFailedToLoad', 'rewarded'],
    initialized: ['admobInitialized', null], initFailed: ['adInitFailed', null]
  };
  window.addEventListener('fhta:ads', function(e){
    var d = e.detail || {}, m = MAP[d.event]; if (!m) return;
    var o = {}; for (var k in d) if (k !== 'event') o[k] = d[k];
    if (m[1]) { o.adType = m[1]; o.type = m[1]; }
    if (d.message && !o.error) o.error = d.message;
    if (d.event === 'interstitialNotReady') o.error = 'not_ready';
    ev(m[0], o);
  });
  window.addEventListener('fhta:reward', function(e){
    var d = e.detail || {};
    if (d.ok) ev('rewardEarned', {adType:'rewarded', type: d.type, rewardType: d.type, amount: d.amount});
    else if (d.error === 'dismissed') ev('adDismissed', {adType:'rewarded', type:'rewarded', rewarded:false});
    else ev('adFailedToShow', {adType:'rewarded', type:'rewarded', error: d.error});
  });

  // ---- deep links: the launch link once per app session, after the page defined its handler.
  function fireDeepLink(u){ if (u && typeof window.onDeepLink === 'function') { try { window.onDeepLink(u); } catch(e){ console.error(e); } } }
  window.addEventListener('fhta:deeplink', function(e){ fireDeepLink(e.detail && e.detail.url); });
  function launchOnce(){
    var u = F.launchUrl(); if (!u) return;
    try { if (sessionStorage.getItem('fhta_dl_done') === u) return; sessionStorage.setItem('fhta_dl_done', u); } catch(e){}
    fireDeepLink(u);
  }
  if (document.readyState === 'complete') setTimeout(launchOnce, 0);
  else window.addEventListener('load', function(){ setTimeout(launchOnce, 0); });
})();
"""
}
