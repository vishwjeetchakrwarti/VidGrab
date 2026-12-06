(function() {
    'use strict';
    try {
        if (window.__vidgrab_hook_installed) return;
        window.__vidgrab_hook_installed = true;

        function sendMessage(data) {
            try {
                if (window.VidGrabDetector && typeof window.VidGrabDetector.postMessage === 'function') {
                    var str = JSON.stringify(data);
                    if (str.length <= 8192) {
                        window.VidGrabDetector.postMessage(str);
                    }
                }
            } catch (e) {}
        }

        // 1. Hook fetch
        if (typeof window.fetch === 'function') {
            var origFetch = window.fetch;
            window.fetch = function() {
                var args = arguments;
                var promise = origFetch.apply(this, args);
                try {
                    promise.then(function(response) {
                        try {
                            if (response && response.headers && typeof response.headers.get === 'function') {
                                var ct = response.headers.get('content-type') || '';
                                var cl = response.headers.get('content-length');
                                var length = cl ? parseInt(cl, 10) : 0;
                                var url = response.url;
                                if (url && (ct.indexOf('video/') !== -1 ||
                                            ct.indexOf('audio/') !== -1 ||
                                            ct.indexOf('application/vnd.apple.mpegurl') !== -1 ||
                                            ct.indexOf('application/x-mpegurl') !== -1 ||
                                            ct.indexOf('application/dash+xml') !== -1)) {
                                    sendMessage({
                                        type: 'CONTENT_TYPE',
                                        url: url,
                                        contentType: ct,
                                        contentLength: length
                                    });
                                }
                            }
                        } catch (e) {}
                    }).catch(function() {});
                } catch (e) {}
                return promise;
            };
        }

        // 2. Hook XMLHttpRequest
        if (typeof window.XMLHttpRequest === 'function') {
            var OrigXHR = window.XMLHttpRequest;
            var origOpen = OrigXHR.prototype.open;
            var origSend = OrigXHR.prototype.send;

            OrigXHR.prototype.open = function(method, url) {
                try {
                    this.__vg_url = url;
                } catch (e) {}
                return origOpen.apply(this, arguments);
            };

            OrigXHR.prototype.send = function() {
                try {
                    this.addEventListener('load', function() {
                        try {
                            var ct = this.getResponseHeader('Content-Type') || '';
                            var cl = this.getResponseHeader('Content-Length');
                            var length = cl ? parseInt(cl, 10) : 0;
                            var url = this.responseURL || this.__vg_url;
                            if (url && (ct.indexOf('video/') !== -1 ||
                                        ct.indexOf('audio/') !== -1 ||
                                        ct.indexOf('application/vnd.apple.mpegurl') !== -1 ||
                                        ct.indexOf('application/x-mpegurl') !== -1 ||
                                        ct.indexOf('application/dash+xml') !== -1)) {
                                sendMessage({
                                    type: 'CONTENT_TYPE',
                                    url: url,
                                    contentType: ct,
                                    contentLength: length
                                });
                            }
                        } catch (e) {}
                    });
                } catch (e) {}
                return origSend.apply(this, arguments);
            };
        }

        // 3. Hook navigator.requestMediaKeySystemAccess (DRM check)
        if (navigator && typeof navigator.requestMediaKeySystemAccess === 'function') {
            var origEME = navigator.requestMediaKeySystemAccess;
            navigator.requestMediaKeySystemAccess = function() {
                try {
                    sendMessage({ type: 'DRM_REQUESTED' });
                } catch (e) {}
                return origEME.apply(this, arguments);
            };
        }

        // 4. Listen for HTML5 <video> / <audio> events
        document.addEventListener('playing', function(event) {
            try {
                var el = event.target;
                if (!el || (el.tagName !== 'VIDEO' && el.tagName !== 'AUDIO')) return;

                var src = el.currentSrc || el.src;
                var duration = (isFinite(el.duration) && el.duration > 0) ? Math.round(el.duration * 1000) : 0;
                var poster = (el.tagName === 'VIDEO' && el.poster) ? el.poster : '';
                var mediaTitle = el.getAttribute('title') || el.getAttribute('aria-label') || '';

                sendMessage({
                    type: 'MEDIA_PLAYING',
                    src: src || '',
                    durationMs: duration,
                    posterUrl: poster,
                    mediaTitle: mediaTitle,
                    isAudio: el.tagName === 'AUDIO'
                });
            } catch (e) {}
        }, true);

        // 5. Send page metadata on DOMContentLoaded / window load
        function reportMetadata() {
            try {
                var ogTitle = '';
                var ogImage = '';
                var ogTitleMeta = document.querySelector('meta[property="og:title"]') || document.querySelector('meta[name="twitter:title"]');
                if (ogTitleMeta) ogTitle = ogTitleMeta.getAttribute('content') || '';
                var ogImageMeta = document.querySelector('meta[property="og:image"]') || document.querySelector('meta[name="twitter:image"]');
                if (ogImageMeta) ogImage = ogImageMeta.getAttribute('content') || '';

                var title = ogTitle || document.title || '';
                var poster = ogImage || '';

                if (title || poster) {
                    sendMessage({
                        type: 'PAGE_METADATA',
                        title: title,
                        posterUrl: poster
                    });
                }
            } catch (e) {}
        }

        if (document.readyState === 'complete' || document.readyState === 'interactive') {
            setTimeout(reportMetadata, 500);
        } else {
            document.addEventListener('DOMContentLoaded', reportMetadata);
            window.addEventListener('load', reportMetadata);
        }

    } catch (e) {}
})();
