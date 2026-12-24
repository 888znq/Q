package com.q.app

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import org.json.JSONTokener
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object ClaudeAskBridge {
    private const val TAG = "QAiPaneBridge"
    private const val JS_IFACE = "QClaudeBridge"

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var busy = false
    @Volatile private var startMs = 0L
    @Volatile private var activeId = ""
    @Volatile private var lastChars = 0
    @Volatile private var activeProvider = "WebAI"

    private var onSentCb: ((Int) -> Unit)? = null
    private var onStreamCb: ((Int, String) -> Unit)? = null
    private var onDoneCb: ((String, String, Long) -> Unit)? = null
    private var onErrorCb: ((String) -> Unit)? = null

    fun attach(web: WebView) {
        web.addJavascriptInterface(this, JS_IFACE)
    }

    fun isBusy(): Boolean = busy

    fun elapsedMs(): Long = if (busy && startMs > 0L) (SystemClock.elapsedRealtime() - startMs) else 0L

    fun providerLabel(url: String?): String {
        val h = runCatching { Uri.parse(url.orEmpty()).host.orEmpty().lowercase() }.getOrDefault("")
        return when {
            h.contains("claude.ai") -> "Claude"
            h.contains("gemini.google") -> "Gemini"
            h.contains("chatgpt.com") || h.contains("openai.com") -> "ChatGPT"
            h.contains("deepseek.com") -> "DeepSeek"
            h.contains("grok.com") || h.contains("x.ai") -> "Grok"
            h.contains("perplexity.ai") -> "Perplexity"
            h.contains("kimi.com") || h.contains("moonshot") -> "Kimi"
            h.contains("aistudio.google") -> "AI Studio"
            h.isNotBlank() -> h
            else -> "WebAI"
        }
    }

    fun ask(
        web: WebView,
        prompt: String,
        onSent: (Int) -> Unit = {},
        onStream: (Int, String) -> Unit = { _, _ -> },
        onDone: (fullText: String, codePatch: String, replyMs: Long) -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        if (busy) {
            onError("AI pane bridge is already busy (${elapsedMs() / 1000}s on $activeProvider).")
            return false
        }
        val url = web.url.orEmpty().trim()
        val lowUrl = url.lowercase()
        if (url.isBlank() || lowUrl == "about:blank") {
            onError("AI pane has no page loaded. Tap the AI button and open any AI chat.")
            return false
        }
        if (lowUrl.contains("/login") || lowUrl.contains("/signin") || lowUrl.contains("/sign_in") || lowUrl.contains("accounts.google.com/v3/signin")) {
            onError("AI pane is on a sign-in page ($url). Open the AI pane and sign in.")
            return false
        }

        busy = true
        lastChars = 0
        activeId = UUID.randomUUID().toString()
        startMs = SystemClock.elapsedRealtime()
        activeProvider = providerLabel(url)
        onSentCb = onSent
        onStreamCb = onStream
        onDoneCb = onDone
        onErrorCb = onError

        Log.i(TAG, "Dispatching prompt (${prompt.length}c) to $activeProvider ($url)")
        val js = ASK_SCRIPT
            .replace("__K__", activeId)
            .replace("__Q__", JSONObject.quote(prompt))
        web.evaluateJavascript(js, null)
        watch(web, activeId)
        return true
    }

    fun cancel(web: WebView? = null) {
        busy = false
        activeId = ""
        lastChars = 0
        onSentCb = null
        onStreamCb = null
        onDoneCb = null
        onErrorCb = null
        if (web != null) {
            main.post {
                runCatching { web.evaluateJavascript("try{if(window.__qaStop)window.__qaStop();}catch(e){}", null) }
            }
        }
    }

    fun captureLatest(
        web: WebView,
        onDone: (fullText: String, codePatch: String) -> Unit,
        onError: (String) -> Unit
    ) {
        main.post {
            web.evaluateJavascript(CAPTURE_SCRIPT) { raw ->
                val str = runCatching {
                    if (raw == null || raw == "null") ""
                    else JSONTokener(raw).nextValue()?.toString().orEmpty()
                }.getOrDefault("")
                val obj = runCatching { JSONObject(str) }.getOrNull()
                if (obj == null || !obj.optBoolean("ok", false)) {
                    onError(obj?.optString("error").orEmpty().ifBlank { "No AI reply found on page." })
                } else {
                    onDone(obj.optString("full", ""), obj.optString("code", ""))
                }
            }
        }
    }

    fun inspectStatusBlocking(web: WebView?): String {
        if (web == null) {
            return JSONObject().put("ready", false).put("error", "AI pane WebView not initialized").toString()
        }
        val latch = CountDownLatch(1)
        var result = ""
        main.post {
            runCatching {
                web.evaluateJavascript(INSPECT_SCRIPT) { raw ->
                    result = runCatching {
                        if (raw == null || raw == "null") ""
                        else JSONTokener(raw).nextValue()?.toString().orEmpty()
                    }.getOrDefault("")
                    latch.countDown()
                }
            }.onFailure { latch.countDown() }
        }
        latch.await(1500L, TimeUnit.MILLISECONDS)
        val obj = runCatching { JSONObject(result) }.getOrElse { JSONObject().put("raw", result) }
        obj.put("bridgeBusy", busy)
        obj.put("elapsedMs", elapsedMs())
        obj.put("lastStreamChars", lastChars)
        return obj.toString()
    }

    @JavascriptInterface
    fun push(key: String, kind: String, text: String, ms: Int) {
        main.post {
            if (!busy || key != activeId) return@post
            when (kind) {
                "sent" -> {
                    Log.i(TAG, "Prompt sent to $activeProvider in ${ms}ms ($text)")
                    onSentCb?.invoke(ms)
                }
                "text" -> {
                    lastChars = text.length
                    onStreamCb?.invoke(text.length, text.takeLast(220))
                }
                "err" -> {
                    val cb = onErrorCb
                    cancel(null)
                    Log.w(TAG, "AI pane error ($activeProvider): $text")
                    cb?.invoke(text.ifBlank { "AI pane bridge error" })
                }
            }
        }
    }

    @JavascriptInterface
    fun pushDone(key: String, fullText: String, codePatch: String, ms: Int) {
        main.post {
            if (!busy || key != activeId) return@post
            val cb = onDoneCb
            val prov = activeProvider
            cancel(null)
            Log.i(TAG, "$prov reply finished in ${ms}ms (full=${fullText.length}c, code=${codePatch.length}c)")
            cb?.invoke(fullText, codePatch, ms.toLong())
        }
    }

    private fun watch(web: WebView, key: String) {
        main.postDelayed({
            if (!busy || key != activeId) return@postDelayed
            if (web.parent == null || elapsedMs() > 210_000L) {
                val cb = onErrorCb
                cancel(web)
                cb?.invoke(if (web.parent == null) "AI session closed during reply." else "Timed out waiting for $activeProvider (210s).")
                return@postDelayed
            }
            web.evaluateJavascript("!!window.__qa") { raw ->
                if (!busy || key != activeId) return@evaluateJavascript
                if (raw == "false") {
                    val cb = onErrorCb
                    cancel(null)
                    cb?.invoke("$activeProvider page reloaded while answering.")
                } else {
                    watch(web, key)
                }
            }
        }, 1500L)
    }

    private const val SHARED_HELPERS = """
  var TOK_SPLIT = '===' + 'SPLIT' + '===';
  var TOK_PULL = '===' + 'PULL' + '===';
  var TOK_END_PATCH = '===' + 'END_PATCH' + '===';
  var TOK_END_PULL = '===' + 'END_PULL' + '===';
  var host = (location.hostname || '').toLowerCase();
  var isClaude = host.indexOf('claude.ai') >= 0;
  var isGemini = host.indexOf('gemini.google') >= 0;
  var isChatGpt = host.indexOf('chatgpt.com') >= 0 || host.indexOf('openai.com') >= 0;
  var isDeepSeek = host.indexOf('deepseek.com') >= 0;

  function deepQueryAll(sel, root) {
    var out = [];
    var seen = new Set();
    function walk(node) {
      if (!node || !node.querySelectorAll) return;
      try {
        var found = node.querySelectorAll(sel);
        for (var i = 0; i < found.length; i++) {
          if (!seen.has(found[i])) { seen.add(found[i]); out.push(found[i]); }
        }
      } catch (e) {}
      try {
        var all = node.querySelectorAll('*');
        for (var j = 0; j < all.length; j++) {
          if (all[j].shadowRoot) walk(all[j].shadowRoot);
        }
      } catch (e) {}
    }
    walk(root || document);
    return out;
  }

  function isVisible(el) {
    if (!el) return false;
    var r = el.getBoundingClientRect();
    if (r.width < 12 || r.height < 12) return false;
    var st = window.getComputedStyle(el);
    return !!(st && st.display !== 'none' && st.visibility !== 'hidden' && st.opacity !== '0');
  }

  function topLevelOnly(list) {
    return list.filter(function(el) {
      var p = el.parentElement;
      while (p) {
        if (list.indexOf(p) >= 0) return false;
        p = p.parentElement;
      }
      return true;
    });
  }

  function isUserNode(el) {
    if (!el) return false;
    var tag = (el.tagName || '').toLowerCase();
    if (tag === 'user-query') return true;
    if (el.getAttribute && (el.getAttribute('data-message-author-role') === 'user' || el.getAttribute('data-testid') === 'user-message')) return true;
    if (el.closest && el.closest('user-query, [data-message-author-role="user"], [data-testid="user-message"]')) return true;
    return false;
  }

  function getReplies() {
    var sets = [];
    if (isClaude) sets.push('[data-is-streaming]', '.font-claude-response', '.font-claude-message');
    else if (isGemini) sets.push('model-response', '.model-response', 'message-content');
    else if (isChatGpt) sets.push('[data-message-author-role="assistant"]');
    else if (isDeepSeek) sets.push('.ds-markdown');
    sets.push('[data-is-streaming]', '[data-message-author-role="assistant"]', 'model-response', '.ds-markdown', '.markdown-body', '.markdown', '.prose', 'article');
    for (var i = 0; i < sets.length; i++) {
      var nodes = deepQueryAll(sets[i]).filter(function(n) { return !isUserNode(n); });
      nodes = topLevelOnly(nodes);
      if (nodes.length) return nodes;
    }
    return [];
  }

  function cleanUiNoise(txt) {
    return (txt || '')
      .replace(/^\s*(content_copy|thumb_up|thumb_down|share|more_vert|volume_up|edit|refresh|Copy|Copy code)\s*$/gmi, '')
      .replace(/\n{3,}/g, '\n\n')
      .trim();
  }

  function readText(r) {
    if (!r) return '';
    if (isClaude) {
      var m = Array.prototype.slice.call(r.querySelectorAll('.standard-markdown, .progressive-markdown'))
        .filter(function(e){ return !e.parentElement || !e.parentElement.closest('.standard-markdown, .progressive-markdown'); });
      if (m.length) return cleanUiNoise(m.map(function(e){ return (e.innerText || '').trim(); }).filter(Boolean).join('\n\n'));
    }
    if (isGemini) {
      var mc = r.querySelector ? (r.querySelector('message-content') || r.querySelector('.markdown') || r) : r;
      return cleanUiNoise(mc.innerText || mc.textContent || '');
    }
    return cleanUiNoise(r.innerText || r.textContent || '');
  }

  function readCode(r, fullText) {
    if (!r) return '';
    var codes = deepQueryAll('pre code, pre', r);
    var picked = [];
    for (var i = 0; i < codes.length; i++) {
      var t = (codes[i].textContent || '').trim();
      if (!t) continue;
      if (t.indexOf(TOK_SPLIT) >= 0 || t.indexOf('==== FILE:') >= 0 || t.indexOf(TOK_PULL) >= 0) {
        if (picked.indexOf(t) < 0) picked.push(t);
      }
    }
    var out = picked.join('\n\n');
    if (out && out.indexOf(TOK_SPLIT) >= 0 && out.indexOf('==== FILE:') < 0 && fullText) {
      var fm = fullText.match(/====\s*FILE:\s*([^\n]+?)\s*====/);
      if (fm) out = fm[0] + '\n' + out;
    }
    return out;
  }

  function findBox() {
    var sels = [];
    if (isGemini) sels.push('rich-textarea div.ql-editor[contenteditable="true"]', 'rich-textarea [contenteditable="true"]', 'div.ql-editor[contenteditable="true"]');
    else if (isClaude) sels.push('[data-testid="chat-input"]', 'div.ProseMirror[contenteditable="true"]');
    else if (isChatGpt) sels.push('#prompt-textarea', 'form [contenteditable="true"]');
    else if (isDeepSeek) sels.push('#chat-input', 'textarea');
    sels.push('#prompt-textarea', '[data-testid="chat-input"]', 'div.ProseMirror[contenteditable="true"]', 'div.ql-editor[contenteditable="true"]', 'div[contenteditable="true"][role="textbox"]', 'textarea', 'div[contenteditable="true"]');
    var cands = [];
    for (var i = 0; i < sels.length; i++) {
      var found = deepQueryAll(sels[i]);
      for (var j = 0; j < found.length; j++) {
        var el = found[j];
        if (!isVisible(el)) continue;
        if (el.disabled || el.readOnly) continue;
        if (el.tagName === 'INPUT' && el.type === 'search') continue;
        if (el.closest && el.closest('article, model-response, [data-message-author-role="assistant"]')) continue;
        if (cands.indexOf(el) < 0) cands.push(el);
      }
      if (cands.length) break;
    }
    if (!cands.length) return null;
    cands.sort(function(a, b) {
      var ra = a.getBoundingClientRect(), rb = b.getBoundingClientRect();
      return rb.bottom - ra.bottom;
    });
    return cands[0];
  }

  function isStopControl(el) {
    var label = ((el.getAttribute && (el.getAttribute('aria-label') || el.getAttribute('title') || el.getAttribute('data-testid'))) || '') + ' ' + (el.innerText || '');
    return /\b(stop|cancel|pause|interrupt)\b/i.test(label);
  }

  function findSend(box) {
    var scopes = [];
    if (box && box.closest) {
      var c = box.closest('form, fieldset, footer, #composer-background, [data-testid="composer"], .input-area-container, .text-input-field');
      if (c) scopes.push(c);
    }
    scopes.push(document);
    var sels = [
      'button#composer-submit-button',
      'button[data-testid="send-button"]',
      'button[aria-label="Send message" i]',
      'button[aria-label="Send prompt" i]',
      'button[aria-label*="Send" i]',
      'button[aria-label*="Submit" i]',
      'button.send-button',
      '.send-button-container button',
      'button[type="submit"]',
      'div[role="button"][aria-label*="Send" i]'
    ];
    for (var s = 0; s < scopes.length; s++) {
      for (var i = 0; i < sels.length; i++) {
        var list = deepQueryAll(sels[i], scopes[s]);
        for (var j = list.length - 1; j >= 0; j--) {
          var b = list[j];
          if (!isVisible(b)) continue;
          if (b.disabled || b.getAttribute('aria-disabled') === 'true') continue;
          if (isStopControl(b)) continue;
          return b;
        }
      }
    }
    if (isDeepSeek && scopes.length > 1) {
      var rbs = deepQueryAll('div[role="button"]', scopes[0]).filter(function(b) {
        return isVisible(b) && b.getAttribute('aria-disabled') !== 'true' && !isStopControl(b);
      });
      if (rbs.length) return rbs[rbs.length - 1];
    }
    return null;
  }

  function isGenerating(r) {
    if (r && r.getAttribute && r.getAttribute('data-is-streaming') === 'true') return true;
    var stops = deepQueryAll('[data-is-streaming="true"], button[data-testid="stop-button"], [data-testid="stop-generating-button"], button[aria-label*="Stop" i], button[aria-label*="Cancel response" i], .stop-button, .ds-icon-stop');
    for (var i = 0; i < stops.length; i++) {
      if (isVisible(stops[i])) return true;
    }
    if (isGemini) {
      var btns = deepQueryAll('button');
      for (var k = 0; k < btns.length; k++) {
        if (!isVisible(btns[k])) continue;
        var t = (btns[k].innerText || '').trim().toLowerCase();
        if (t === 'stop' || t === 'stop_circle') return true;
      }
    }
    return false;
  }
"""

    private const val ASK_SCRIPT = """
(async function(){
  var KEY = '__K__', t0 = performance.now();
  var ms = function(){ return Math.round(performance.now() - t0); };
  var stopped = false;
  var activeObserver = null;
  var activeTimer = null;
  var activePoll = null;
  window.__qa = { done: false };
  window.__qaStop = function(){
    stopped = true;
    try { if (activeObserver) activeObserver.disconnect(); } catch(e) {}
    try { if (activeTimer) clearTimeout(activeTimer); } catch(e) {}
    try { if (activePoll) clearInterval(activePoll); } catch(e) {}
    window.__qa = { done: true };
  };
$SHARED_HELPERS
  function waitFor(find, limit, what) {
    return new Promise(function(ok, no) {
      if (stopped) return no('cancelled');
      var first = find();
      if (first) return ok(first);
      var done = false;
      function finish(val, err) {
        if (done) return;
        done = true;
        try { watcher.disconnect(); } catch(e) {}
        clearTimeout(timer);
        clearInterval(poll);
        activeObserver = null; activeTimer = null; activePoll = null;
        if (err) no(err); else ok(val);
      }
      function check() {
        if (stopped) return finish(null, 'cancelled');
        var v = find();
        if (v) finish(v, null);
      }
      var watcher = new MutationObserver(check);
      activeObserver = watcher;
      watcher.observe(document.documentElement, { subtree: true, childList: true, attributes: true, characterData: true });
      var poll = setInterval(check, 300);
      activePoll = poll;
      var timer = setTimeout(function(){ finish(null, what); }, limit);
      activeTimer = timer;
    });
  }

  function writeBox(box, text) {
    box.focus();
    var tag = (box.tagName || '').toUpperCase();
    if (tag === 'TEXTAREA' || tag === 'INPUT') {
      var proto = tag === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
      var desc = Object.getOwnPropertyDescriptor(proto, 'value');
      if (desc && desc.set) desc.set.call(box, text);
      else box.value = text;
      box.dispatchEvent(new Event('input', { bubbles: true }));
      box.dispatchEvent(new Event('change', { bubbles: true }));
      return;
    }
    try {
      document.execCommand('selectAll');
      document.execCommand('delete', false, '');
    } catch(e) {}
    var minOk = Math.min(Math.floor(text.length * 0.4), 30);
    var inserted = false;
    try {
      var dt = new DataTransfer();
      dt.setData('text/plain', text);
      var ev = new ClipboardEvent('paste', { clipboardData: dt, bubbles: true, cancelable: true });
      box.dispatchEvent(ev);
      if ((box.innerText || box.textContent || '').trim().length >= minOk) inserted = true;
    } catch(e) {}
    if (!inserted) {
      try {
        document.execCommand('selectAll');
        document.execCommand('insertText', false, text);
        if ((box.innerText || box.textContent || '').trim().length >= minOk) inserted = true;
      } catch(e) {}
    }
    if (!inserted) {
      box.textContent = text;
      box.dispatchEvent(new Event('input', { bubbles: true }));
      box.dispatchEvent(new Event('change', { bubbles: true }));
    }
  }

  try {
    var box = await waitFor(findBox, 12000, 'Chat input box not found on ' + host + '. Are you signed in?');
    var oldList = getReplies();
    var oldSet = new Set(oldList);
    var oldLastText = oldList.length ? readText(oldList[oldList.length - 1]) : '';
    var promptText = __Q__;
    var promptPrefix = promptText.replace(/\s+/g, '').slice(0, 60);

    writeBox(box, promptText);
    await new Promise(function(r){ setTimeout(r, 150); });

    var sendMethod = 'button';
    var sendBtn = null;
    try {
      sendBtn = await waitFor(function(){ return findSend(box); }, 4500, 'no_btn');
    } catch (e) { sendBtn = null; }

    if (sendBtn) {
      sendBtn.click();
    } else {
      sendMethod = 'enter_key';
      box.focus();
      box.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true }));
      box.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
    }
    QClaudeBridge.push(KEY, 'sent', host + ':' + sendMethod, ms());

    var last = '', lastChangeAt = 0, lastPushAt = 0, endAt = 0, sawStreaming = false;
    var reply = await waitFor(function(){
      var cur = getReplies();
      var fresh = cur.filter(function(e){ return !oldSet.has(e); });
      var r = fresh.length ? fresh[fresh.length - 1] : null;
      if (!r && cur.length) {
        var tail = cur[cur.length - 1];
        var tailTxt = readText(tail);
        if (tailTxt && tailTxt !== oldLastText && tailTxt.length > oldLastText.length + 12) r = tail;
      }
      if (!r) return null;
      var txt = readText(r);
      var normTxt = txt.replace(/\s+/g, '');
      if (!normTxt || (promptPrefix.length > 20 && normTxt.indexOf(promptPrefix) === 0 && normTxt.length <= promptText.replace(/\s+/g, '').length + 20)) {
        return null;
      }
      var now = performance.now();
      var gen = isGenerating(r);
      if (gen) sawStreaming = true;
      if (txt !== last) {
        last = txt;
        lastChangeAt = now;
        endAt = ms();
        if (now - lastPushAt >= 250) {
          lastPushAt = now;
          QClaudeBridge.push(KEY, 'text', txt, endAt);
        }
      }
      if (gen) return null;
      if (isClaude && r.getAttribute && r.getAttribute('data-is-streaming') === 'false') {
        return (now - lastChangeAt >= 120) ? r : null;
      }
      var hasEndMarker = txt.indexOf(TOK_END_PATCH) >= 0 || txt.indexOf(TOK_END_PULL) >= 0;
      var settleMs = hasEndMarker ? 600 : (sawStreaming ? 1400 : 2200);
      return (lastChangeAt > 0 && (now - lastChangeAt) >= settleMs) ? r : null;
    }, 195000, 'Timed out waiting for ' + host + ' to finish replying.');

    await new Promise(function(r){ setTimeout(r, 150); });
    if (stopped) return;
    var finalText = readText(reply);
    var codeText = readCode(reply, finalText);
    window.__qa = { done: true };
    QClaudeBridge.pushDone(KEY, finalText, codeText, finalText === last ? endAt : ms());
  } catch (error) {
    window.__qa = { done: true };
    if (!stopped) QClaudeBridge.push(KEY, 'err', String(error), ms());
  }
})();
"""

    private const val CAPTURE_SCRIPT = """
(function(){
  try {
$SHARED_HELPERS
    var list = getReplies();
    if (!list.length) return JSON.stringify({ ok: false, error: 'No AI replies found on ' + host });
    var r = list[list.length - 1];
    var full = readText(r);
    var code = readCode(r, full);
    return JSON.stringify({ ok: true, full: full, code: code });
  } catch(e) {
    return JSON.stringify({ ok: false, error: String(e) });
  }
})();
"""

    private const val INSPECT_SCRIPT = """
(function(){
  try {
$SHARED_HELPERS
    var box = findBox();
    var list = getReplies();
    var last = list.length ? list[list.length - 1] : null;
    var preview = last ? readText(last).replace(/\s+/g, ' ').slice(-320) : '';
    var p = (location.pathname || '').toLowerCase();
    var onLogin = p.indexOf('/login') >= 0 || p.indexOf('/signin') >= 0 || p.indexOf('/sign_in') >= 0;
    return JSON.stringify({
      url: location.href,
      host: host,
      hasInputBox: !!box,
      signedIn: !!box && !onLogin,
      replyCount: list.length,
      isStreaming: isGenerating(last),
      latestPreview: preview
    });
  } catch(e) {
    return JSON.stringify({ error: String(e) });
  }
})();
"""
}