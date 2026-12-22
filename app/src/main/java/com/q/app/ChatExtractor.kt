package com.q.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.WebView
import android.widget.Toast
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Reads the chat open in the active AI session and offers Copy and Save. Nothing is uploaded. */
object ChatExtractor {
    private const val CLIPBOARD_LIMIT = 400_000
    private val main = Handler(Looper.getMainLooper())
    private var busyUntil = 0L

    fun extract(activity: Activity, web: WebView) {
        val now = System.currentTimeMillis()
        if (now < busyUntil) return toast(activity, "Already reading the chat")
        busyUntil = now + 150_000
        toast(activity, "Reading chat...")
        web.evaluateJavascript(SCRIPT, null)
        poll(activity, web)
    }

    private fun poll(activity: Activity, web: WebView) {
        main.postDelayed({
            if (activity.isDestroyed) return@postDelayed
            val ask = "(function(){var q=window.__qx;return q?(q.done?JSON.stringify(q):'wait'):'gone';})()"
            web.evaluateJavascript(ask) { raw ->
                val value = runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
                if (value == "wait" && System.currentTimeMillis() < busyUntil) {
                    poll(activity, web)
                } else {
                    busyUntil = 0L
                    val result = runCatching { JSONObject(value.orEmpty()) }.getOrNull()
                    val text = result?.optString("text").orEmpty()
                    if (result == null || text.isBlank()) {
                        toast(activity, "Could not read this chat. Try again.")
                    } else {
                        show(activity, web, result, text)
                    }
                }
            }
        }, 200L)
    }

    private fun show(activity: Activity, web: WebView, result: JSONObject, text: String) {
        val found = when {
            result.optBoolean("page") -> "page text (no chat messages found)"
            result.optBoolean("partial") -> "${result.optInt("count")} messages (oldest may be missing)"
            else -> "${result.optInt("count")} messages"
        }
        // Say why if the one-request method failed and the chat had to be scrolled.
        val why = result.optString("why")
        val title = (if (copy(activity, text)) "Copied " else "Read ") + found +
            (if (why.isEmpty()) "" else " (slow method: $why)")
        val site = web.url.orEmpty().substringAfter("://").substringBefore("/").removePrefix("www.").substringBefore(".")
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setPositiveButton("Copy all", null)
            .setNeutralButton("Save file", null)
            .create()
        dialog.show()
        // Set after show() so Copy and Save leave the dialog open.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { copy(activity, text) }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val message = runCatching { save(activity, text, site.ifBlank { "page" }) }
                .getOrElse { "Save failed: ${it.message}" }
            toast(activity, message)
        }
    }

    private fun copy(activity: Activity, text: String): Boolean {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return runCatching {
            clipboard.setPrimaryClip(ClipData.newPlainText("chat", text.takeLast(CLIPBOARD_LIMIT)))
        }.onSuccess {
            val note = if (text.length > CLIPBOARD_LIMIT) "Too long: copied the last part. Save file keeps all." else "Copied"
            toast(activity, note)
        }.onFailure { toast(activity, "Too long to copy. Use Save file.") }.isSuccess
    }

    private fun save(activity: Activity, text: String, site: String): String {
        val name = "chat-$site-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = activity.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("could not create the file")
            val stream = activity.contentResolver.openOutputStream(uri) ?: error("could not open the file")
            stream.use { it.write(text.toByteArray()) }
            return "Saved to Downloads/$name"
        }
        val file = File(activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), name)
        file.writeText(text)
        return "Saved: ${file.absolutePath}"
    }

    private fun toast(activity: Activity, text: String) =
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()

    // First asks the site for the whole chat using the signed-in page. If that fails, it scrolls
    // from the newest message to the oldest, because long chats only load part of the history.
    private val SCRIPT = """
(function(){
  var host = location.hostname, path = location.pathname, started = 0, still = 0, list = [];
  var state = window.__qx = {done:false};
  function format(messages){ return messages.map(function(m){ return '### ' + m.r + '\n' + m.t; }).join('\n\n'); }
  async function get(url, options){
    var stop = new AbortController(), timer = setTimeout(function(){ stop.abort(); }, 20000);
    try {
      var reply = await fetch(url, Object.assign({credentials:'include', signal:stop.signal}, options));
      if (!reply.ok) throw new Error('HTTP ' + reply.status);
      return await reply.text();
    } finally { clearTimeout(timer); }
  }
  async function chatgpt(){
    var id = (path.match(/\/c\/([0-9a-zA-Z-]{16,})/) || [])[1];
    if (!id) throw new Error('no chat id');
    var token = JSON.parse(await get('/api/auth/session')).accessToken;
    if (!token) throw new Error('not signed in');
    var data = JSON.parse(await get('/backend-api/conversation/' + id, {headers:{Authorization:'Bearer ' + token}}));
    var out = [], key = data.current_node;
    while (key && data.mapping[key]) {
      var m = data.mapping[key].message;
      key = data.mapping[key].parent;
      if (!m || (m.metadata && m.metadata.is_visually_hidden_from_conversation)) continue;
      var who = m.author.role, c = m.content || {};
      if (who !== 'user' && who !== 'assistant') continue;
      if (m.recipient && m.recipient !== 'all') continue;
      if (c.content_type !== 'text' && c.content_type !== 'multimodal_text') continue;
      var t = (c.parts || []).map(function(p){ return typeof p === 'string' ? p : (p && p.text) || ''; }).join('\n');
      t = t.replace(/\ue200[^\ue201]*\ue201/g, '').trim();
      if (t) out.push({r: who === 'user' ? 'YOU' : 'AI', t:t});
    }
    return out.reverse();
  }
  async function claude(){
    var id = (path.match(/\/chat\/([0-9a-f-]{36})/) || [])[1];
    if (!id) throw new Error('no chat id');
    var saved = document.cookie.match(/lastActiveOrg=([0-9a-f-]+)/);
    var orgs = saved ? [saved[1]] : JSON.parse(await get('/api/organizations')).map(function(o){ return o.uuid; });
    var data = null, error = null;
    for (var i = 0; i < orgs.length && !data; i++) {
      try {
        data = JSON.parse(await get('/api/organizations/' + orgs[i] + '/chat_conversations/' + id + '?tree=True&rendering_mode=messages&render_all_tools=true'));
      } catch (e) { error = e; }
    }
    if (!data) throw error || new Error('no account');
    var byId = {}, chain = [];
    data.chat_messages.forEach(function(m){ byId[m.uuid] = m; });
    for (var key = data.current_leaf_message_uuid; byId[key]; key = byId[key].parent_message_uuid) chain.unshift(byId[key]);
    return (chain.length ? chain : data.chat_messages).map(function(m){
      var t = (m.content || []).map(function(p){
        if (p.type === 'text') return p.text;
        if (p.type === 'tool_use' && p.input && p.input.content) return '\n```\n' + p.input.content + '\n```\n';
        return '';
      }).join('').trim();
      return {r: m.sender === 'human' ? 'YOU' : 'AI', t: t || (m.text || '').trim()};
    }).filter(function(m){ return m.t; });
  }
  async function gemini(){
    var found = path.match(/^(\/u\/[0-9]+)?\/(?:app|gem\/[^\/]+)\/([0-9a-f]{8,})/);
    if (!found) throw new Error('no chat id');
    var page = window.WIZ_global_data || {};
    if (!page.SNlM0e) throw new Error('not signed in');
    var turns = [], seen = {}, next = null;
    for (var n = 0; n < 50; n++) {
      var query = new URLSearchParams({rpcids:'hNvQHb', rt:'c', hl:'en', _reqid:String(100000 * (n + 1)), 'source-path':path, bl:page.cfb2h || '', 'f.sid':page.FdrFJe || ''});
      var request = JSON.stringify(['c_' + found[2], 1000, next, 1, [1], [4], null, 1]);
      var body = null, added = 0;
      try {
        var reply = await get((found[1] || '') + '/_/BardChatUi/data/batchexecute?' + query, {
          method:'POST',
          headers:{'Content-Type':'application/x-www-form-urlencoded;charset=utf-8', 'X-Same-Domain':'1'},
          body:new URLSearchParams({at:page.SNlM0e, 'f.req':JSON.stringify([[['hNvQHb', request, null, 'generic']]])}).toString()
        });
        reply.split('\n').forEach(function(line){
          if (line.charAt(0) !== '[') return;
          JSON.parse(line).forEach(function(part){
            if (part[0] === 'wrb.fr' && part[1] === 'hNvQHb' && part[2]) body = JSON.parse(part[2]);
          });
        });
      } catch (e) { if (!n) throw e; state.partial = true; break; }
      ((body && body[0]) || []).forEach(function(turn){
        var key = String(turn[0] && turn[0][1]);
        if (!seen[key]) { seen[key] = true; turns.push(turn); added++; }
      });
      next = body && typeof body[1] === 'string' ? body[1] : null;
      if (!next || !added) break;
    }
    var out = [];
    turns.reverse().forEach(function(turn){
      var asked = turn[2] && turn[2][0] && turn[2][0][0];
      var best = turn[3] && turn[3][0] && turn[3][0][0];
      var answer = (best && best[1] && best[1][0]) || '';
      if (answer.indexOf('googleusercontent.com/card_content') >= 0 && best[22]) answer = best[22][0] || answer;
      answer = answer.replace(/https?:\/\/googleusercontent\.com\/\S+/g, '').trim();
      if (asked) out.push({r:'YOU', t:asked});
      if (answer) out.push({r:'AI', t:answer});
    });
    return out;
  }
  function all(s, root){ return Array.prototype.slice.call((root || document).querySelectorAll(s)); }
  function nodes(){
    if (host.indexOf('chatgpt') >= 0 || host.indexOf('openai') >= 0) return all('[data-message-author-role]');
    if (host.indexOf('gemini') >= 0) return all('user-query, model-response');
    if (host.indexOf('claude') >= 0) return all('[data-testid="user-message"], [data-is-streaming]');
    return [];
  }
  function role(el){
    var r = el.getAttribute('data-message-author-role');
    if (r) return r === 'user' ? 'YOU' : 'AI';
    return (el.tagName === 'USER-QUERY' || el.getAttribute('data-testid') === 'user-message') ? 'YOU' : 'AI';
  }
  function text(el){
    var body = el;
    if (el.tagName === 'USER-QUERY') body = el.querySelector('.query-text') || el;
    if (el.tagName === 'MODEL-RESPONSE') body = el.querySelector('message-content') || el;
    var out = body.innerText || body.textContent || '';
    all('pre', body).forEach(function(pre){
      var shown = pre.innerText || pre.textContent || '';
      var at = shown ? out.indexOf(shown) : -1;
      if (at < 0) return;
      var code = (pre.querySelector('code') || pre).textContent.replace(/\n+${'$'}/, '');
      out = out.slice(0, at) + '\n```\n' + code + '\n```\n' + out.slice(at + shown.length);
    });
    return out.trim();
  }
  function snapshot(){
    var seen = {};
    return nodes().map(function(el){
      var r = role(el), t = text(el);
      var box = el.closest('[data-message-id], .conversation-container[id]');
      var k = box ? (box.getAttribute('data-message-id') || box.id) + r : '';
      if (!k) { seen[r + t] = (seen[r + t] || 0) + 1; k = r + t + '#' + seen[r + t]; }
      return {k:k, r:r, t:t};
    }).filter(function(m){ return m.t; });
  }
  function index(k){ for (var i = 0; i < list.length; i++) if (list[i].k === k) return i; return -1; }
  function add(at, items){ list.splice.apply(list, [at, 0].concat(items)); }
  function merge(found){
    var pending = [], last = -1;
    found.forEach(function(m){
      var i = index(m.k);
      if (i < 0) { pending.push(m); return; }
      if (m.t.length > list[i].t.length) list[i] = m;
      add(i, pending);
      last = i + pending.length;
      pending = [];
    });
    if (pending.length) add(last < 0 ? 0 : last + 1, pending);
  }
  function scroller(){
    var n = nodes(), el = n.length ? n[0].parentElement : null;
    while (el && el !== document.body && el !== document.documentElement) {
      if (el.scrollHeight > el.clientHeight + 20 && /auto|scroll/.test(getComputedStyle(el).overflowY)) return el;
      el = el.parentElement;
    }
    return document.scrollingElement || document.documentElement;
  }
  function finish(partial){
    var count = list.length;
    var out = format(list);
    if (!count) { var m = document.querySelector('main') || document.body; out = (m.innerText || m.textContent || '').trim(); }
    var s = scroller(); s.scrollTop = s.scrollHeight;
    state.text = out; state.count = count; state.page = !count; state.partial = partial; state.done = true;
  }
  function step(){
    try {
      var before = list.length;
      merge(snapshot());
      var s = scroller(), top = s.scrollTop <= 2;
      still = (top && list.length === before) ? still + 1 : 0;
      if (still >= 3) return finish(false);
      if (Date.now() - started > 120000) return finish(true);
      s.scrollTop = Math.max(0, s.scrollTop - Math.max(200, s.clientHeight * 0.8));
      setTimeout(step, top ? 1200 : 250);
    } catch (e) { state.text = ''; state.done = true; }
  }
  function scrollThrough(){
    started = Date.now();
    var first = scroller(); first.scrollTop = first.scrollHeight;
    setTimeout(step, 600);
  }
  var direct = host === 'chatgpt.com' ? chatgpt : host === 'gemini.google.com' ? gemini : host === 'claude.ai' ? claude : null;
  if (!direct) return scrollThrough();
  direct().then(function(messages){
    if (!messages.length) throw new Error('empty reply');
    state.text = format(messages); state.count = messages.length; state.done = true;
  }).catch(function(e){
    state.why = String((e && e.message) || e); state.partial = false;
    scrollThrough();
  });
})();
"""
}
