package com.myapps.networkmonitor.core.vodafone

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import android.webkit.JavascriptInterface

data class CapturedWebEvent(
    val kind: String,
    val url: String = "",
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: String? = null,
    val responseText: String = "",
    val pageUrl: String = "",
    val manual: Boolean = false,
)

class AndroidIspWebBridge(
    private val onEvent: (CapturedWebEvent) -> Unit,
) {
    @JavascriptInterface
    fun postMessage(payloadJson: String) {
        val parsed = parseCapturedWebEvent(payloadJson) ?: return
        onEvent(parsed)
    }

    companion object {
        const val JS_INTERFACE_NAME = "AndroidIspBridge"

        fun parseCapturedWebEvent(payloadJson: String): CapturedWebEvent? = runCatching {
            val obj = Json.parseToJsonElement(payloadJson) as? JsonObject ?: return null
            val kind = obj["kind"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() } ?: return null
            val headersMap = linkedMapOf<String, String>()
            val headersObj = obj["headers"] as? JsonObject
            headersObj?.forEach { (k, v) ->
                v.jsonPrimitive.contentOrNull?.let { headersMap[k] = it }
            }
            val bodyVal = obj["body"]?.let { if (it is JsonNull) null else (it as? JsonPrimitive)?.contentOrNull }
            val respText = obj["responseText"]?.let { (it as? JsonPrimitive)?.contentOrNull }
                ?: obj["text"]?.let { (it as? JsonPrimitive)?.contentOrNull }
                ?: ""
            CapturedWebEvent(
                kind = kind,
                url = obj["url"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: "",
                method = obj["method"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: "GET",
                headers = headersMap,
                body = bodyVal,
                responseText = respText,
                pageUrl = obj["pageURL"]?.let { (it as? JsonPrimitive)?.contentOrNull } ?: "",
                manual = obj["manual"]?.let { (it as? JsonPrimitive)?.booleanOrNull } ?: false,
            )
        }.getOrNull()
    }
}

object IspWebCaptureScript {
    val CAPTURE_JS: String = """
        (() => {
          if (window.__nmISPHooked) return;
          window.__nmISPHooked = true;

          const ignoredHosts = [
            'google-analytics.com', 'googletagmanager.com', 'doubleclick.net',
            'facebook.net', 'facebook.com/tr', 'hotjar.com', 'clarity.ms',
            'sentry.io', 'appsflyer.com', 'branch.io', 'datadoghq.com',
            'newrelic.com', 'segment.io', 'mixpanel.com'
          ];

          function shouldSkipURL(urlStr) {
            if (!urlStr || typeof urlStr !== 'string') return true;
            const lower = urlStr.toLowerCase();
            for (const h of ignoredHosts) {
              if (lower.includes(h)) return true;
            }
            const isCMS = lower.includes('/i18n/') || lower.includes('/assets/') ||
              lower.includes('/webcontentapiv2/') || lower.includes('web_chat') ||
              lower.includes('eligibleproductoffering') ||
              (lower.endsWith('.json') && !lower.includes('/services/dxl/'));
            if (isCMS) return true;
            if (lower.includes('vodafone') && !lower.includes('/services/dxl/') && !lower.includes('/protocol/openid-connect/token')) return true;
            return false;
          }

          function normalizeHeaders(raw) {
            const out = {};
            if (!raw) return out;
            try {
              if (typeof Headers !== 'undefined' && raw instanceof Headers) {
                raw.forEach((v, k) => { out[k] = String(v); });
              } else if (Array.isArray(raw)) {
                for (const item of raw) {
                  if (Array.isArray(item) && item.length >= 2) out[String(item[0])] = String(item[1]);
                }
              } else if (typeof raw === 'object') {
                for (const k of Object.keys(raw)) out[k] = String(raw[k]);
              }
            } catch (_) {}
            return out;
          }

          function safePost(payload) {
            try {
              if (window.AndroidIspBridge && typeof window.AndroidIspBridge.postMessage === 'function') {
                window.AndroidIspBridge.postMessage(JSON.stringify(payload));
              }
            } catch (_) {}
          }

          function maybeEmitJSON(urlStr, method, headers, body, status, text) {
            if (status < 200 || status >= 300) return;
            if (!text || text.length === 0 || text.length > 512000) return;
            if (shouldSkipURL(urlStr)) return;
            const trimmed = text.trim();
            if (!(trimmed.startsWith('{') || trimmed.startsWith('['))) return;
            if (urlStr.includes('/protocol/openid-connect/token')) {
              safePost({
                kind: 'oauth',
                url: urlStr,
                body: (typeof body === 'string') ? body : null,
                responseText: trimmed,
                pageURL: window.location.href
              });
              return;
            }
            safePost({
              kind: 'api',
              url: urlStr,
              method: (method || 'GET').toUpperCase(),
              headers: headers || {},
              body: (typeof body === 'string') ? body : null,
              responseText: trimmed,
              pageURL: window.location.href
            });
          }

          if (window.fetch) {
            const origFetch = window.fetch.bind(window);
            window.fetch = function(input, init) {
              let reqURL = '';
              let method = 'GET';
              let headers = {};
              let bodyStr = null;
              try {
                if (typeof Request !== 'undefined' && input instanceof Request) {
                  reqURL = input.url || '';
                  method = input.method || 'GET';
                  headers = normalizeHeaders(input.headers);
                } else {
                  reqURL = String(input || '');
                }
                if (init) {
                  if (init.method) method = String(init.method);
                  if (init.headers) headers = Object.assign(headers, normalizeHeaders(init.headers));
                  if (typeof init.body === 'string') bodyStr = init.body;
                }
                if (reqURL && !reqURL.startsWith('http')) reqURL = new URL(reqURL, window.location.href).href;
              } catch (_) {}
              return origFetch(input, init).then(resp => {
                try {
                  const clone = resp.clone();
                  const resolvedURL = resp.url || reqURL;
                  clone.text().then(txt => {
                    maybeEmitJSON(resolvedURL, method, headers, bodyStr, resp.status, txt);
                  }).catch(() => {});
                } catch (_) {}
                return resp;
              });
            };
          }

          if (window.XMLHttpRequest) {
            const origOpen = XMLHttpRequest.prototype.open;
            const origSetHeader = XMLHttpRequest.prototype.setRequestHeader;
            const origSend = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.open = function(method, url) {
              this.__nmMethod = method || 'GET';
              try { this.__nmURL = new URL(String(url || ''), window.location.href).href; } catch (_) { this.__nmURL = String(url || ''); }
              this.__nmHeaders = {};
              return origOpen.apply(this, arguments);
            };
            XMLHttpRequest.prototype.setRequestHeader = function(key, val) {
              if (this.__nmHeaders && key) this.__nmHeaders[String(key)] = String(val);
              return origSetHeader.apply(this, arguments);
            };
            XMLHttpRequest.prototype.send = function(body) {
              const xhr = this;
              const bodyStr = (typeof body === 'string') ? body : null;
              xhr.addEventListener('load', function() {
                try {
                  if (xhr.responseType === '' || xhr.responseType === 'text') {
                    maybeEmitJSON(xhr.responseURL || xhr.__nmURL || '', xhr.__nmMethod || 'GET', xhr.__nmHeaders || {}, bodyStr, xhr.status, xhr.responseText);
                  }
                } catch (_) {}
              });
              return origSend.apply(this, arguments);
            };
          }

          window.__nmScanQuotaDOM = function(isManual) {
            try {
              const text = (document.body && document.body.innerText) ? document.body.innerText.slice(0, 35000) : '';
              safePost({ kind: 'dom', pageURL: window.location.href, text: text, manual: !!isManual });
            } catch (_) {}
          };
        })();
    """.trimIndent()
}
