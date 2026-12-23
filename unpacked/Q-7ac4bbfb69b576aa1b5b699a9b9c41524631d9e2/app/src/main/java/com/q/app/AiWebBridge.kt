package com.q.app

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject

class AiWebBridge(
    private val webView: WebView,
    private val onReadyDetected: (replyText: String) -> Unit,
    private val onPullDetected: (specs: List<String>) -> Unit,
    private val onPatchDetected: (rawPatch: String, turnKey: String) -> Unit,
    private val onNonPatchReply: (replyPreview: String) -> Unit,
    private val onStreamProgress: (charCount: Int) -> Unit,
    private val onBridgeError: (code: String, reason: String) -> Unit,
    private val onSlowWarning: (idleSec: Int, totalSec: Int, generating: Boolean) -> Unit = { _, _, _ -> },
    private val onHeartbeat: (kind: String, charCount: Int, generating: Boolean, elapsedMs: Long) -> Unit = { _, _, _, _ -> },
    private val onLatePatchDetected: (rawPatch: String, turnKey: String) -> Unit = { _, _ -> }
) {
    companion object {
        private const val TAG = "AiWebBridge"
        private const val WATCH_TAG = "QPatchWatcher"
        private const val JS_IFACE = "QAiBridge"
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @SuppressLint("JavascriptInterface")
    fun attach() {
        webView.addJavascriptInterface(this, JS_IFACE)
    }

    fun stopWatching(keepPassive: Boolean = false) {
        val js = if (keepPassive) {
            "try{if(window.__Q_AI_POLL){clearInterval(window.__Q_AI_POLL);window.__Q_AI_POLL=null;}}catch(e){}"
        } else {
            "try{if(window.__Q_AI_POLL){clearInterval(window.__Q_AI_POLL);window.__Q_AI_POLL=null;}if(window.__Q_AI_PASSIVE){clearInterval(window.__Q_AI_PASSIVE);window.__Q_AI_PASSIVE=null;}}catch(e){}"
        }
        mainHandler.post { webView.evaluateJavascript(js, null) }
    }

    fun captureLatestFromPage() {
        val js = """
            (function(){
              var TOK_SPLIT = '===' + 'SPLIT' + '===';
              var TOK_END_PATCH = '===' + 'END_PATCH' + '===';
              function deepQueryAll(sel, root){
                var out = [];
                var stack = [root || document];
                while(stack.length){
                  var cur = stack.pop();
                  if(!cur) continue;
                  try {
                    var hit = cur.querySelectorAll(sel);
                    for(var i=0;i<hit.length;i++) out.push(hit[i]);
                  } catch(_) {}
                  try {
                    var all = cur.querySelectorAll('*');
                    for(var j=0;j<all.length;j++){
                      if(all[j].shadowRoot) stack.push(all[j].shadowRoot);
                    }
                  } catch(_) {}
                }
                return out;
              }
              function deepText(el){
                if(!el) return '';
                var hasShadow = !!el.shadowRoot;
                if(!hasShadow){
                  try {
                    var all = el.querySelectorAll('*');
                    for(var s=0;s<all.length;s++){
                      if(all[s].shadowRoot){ hasShadow = true; break; }
                    }
                  } catch(_) {}
                }
                if(!hasShadow) return (el.innerText || el.textContent || '').trim();
                var parts = [];
                (function walk(node){
                  if(!node) return;
                  if(node.nodeType === 3){
                    var v = (node.nodeValue || '').trim();
                    if(v) parts.push(v);
                    return;
                  }
                  if(node.nodeType === 1){
                    var tag = node.tagName;
                    if(tag === 'SCRIPT' || tag === 'STYLE' || tag === 'SVG' || tag === 'NOSCRIPT') return;
                    if(node.shadowRoot) walk(node.shadowRoot);
                  }
                  var ch = node.childNodes || [];
                  for(var i=0;i<ch.length;i++) walk(ch[i]);
                })(el);
                return parts.join('\n').trim();
              }
              var host = (location.hostname || '').toLowerCase();
              var sels = host.indexOf('gemini') >= 0
                ? ['model-response', 'message-content', '.response-container-content', '.model-response-text', 'response-container']
                : host.indexOf('claude') >= 0
                  ? ['div[data-is-streaming]', '.font-claude-response', '.font-claude-message', '[data-testid="chat-message-content"]']
                  : ['[data-message-author-role="assistant"]', 'model-response', 'article'];
              var nodes = [];
              for(var i=0;i<sels.length;i++){
                var l = deepQueryAll(sels[i], document);
                if(l && l.length){ nodes = l; break; }
              }
              if(!nodes.length){
                if(window.QAiBridge) window.QAiBridge.onErrorCode('PATCH_PARSE_ERROR', 'No assistant message found on page');
                return;
              }
              var latest = nodes[nodes.length - 1];
              var raw = deepText(latest);
              if(raw.indexOf(TOK_SPLIT) < 0){
                if(window.QAiBridge) window.QAiBridge.onNonPatch(raw.slice(0, 320));
                return;
              }
              var codes = deepQueryAll('pre code, pre', latest);
              var picked = [];
              for(var c=0;c<codes.length;c++){
                var t = (codes[c].textContent || '').trim();
                if(t.indexOf(TOK_SPLIT) >= 0 || t.indexOf('==== FILE:') >= 0){
                  if(picked.indexOf(t) < 0) picked.push(t);
                }
              }
              var out = picked.length ? picked.join('\n') : raw;
              if(out.indexOf('==== FILE:') < 0){
                var fm = raw.match(/====\s*FILE:\s*([^\n]+?)\s*====/);
                if(fm) out = fm[0] + '\n' + out;
              }
              if(out.indexOf(TOK_END_PATCH) < 0) out = out + '\n' + TOK_END_PATCH;
              var tKey = (latest.getAttribute && (latest.getAttribute('data-message-id') || latest.getAttribute('data-response-id') || latest.id)) || ('manual-' + nodes.length);
              if(window.QAiBridge) window.QAiBridge.onPatchWithTurn(out, tKey);
            })();
        """.trimIndent()
        mainHandler.post { webView.evaluateJavascript(js, null) }
    }

    fun injectAndWatch(text: String, expectMode: String) {
        val qText = JSONObject.quote(text)
        val qMode = JSONObject.quote(expectMode)
        val js = """
            (function(){
              var PAYLOAD = $qText;
              var MODE = $qMode;
              var TOK_SPLIT = '===' + 'SPLIT' + '===';
              var TOK_END_PATCH = '===' + 'END_PATCH' + '===';
              var END_PATCH_RE = /={1,4}\s*END_PATCH\s*={1,4}/i;
              var PULL_START_RE = /={1,4}\s*PULL\s*={1,4}/i;
              var PULL_END_RE = /={1,4}\s*END_PULL\s*={1,4}/i;

              var SOFT_WARN_IDLE_MS = 35000;
              var HARD_STALL_IDLE_MS = 90000;
              var MAX_CEILING_MS = 600000;
              var PASSIVE_TTL_MS = 600000;

              try {
                if(window.__Q_AI_POLL){ clearInterval(window.__Q_AI_POLL); window.__Q_AI_POLL = null; }
                if(window.__Q_AI_PASSIVE){ clearInterval(window.__Q_AI_PASSIVE); window.__Q_AI_PASSIVE = null; }
              } catch(_) {}

              function isVisible(el){
                if(!el) return false;
                var r = el.getBoundingClientRect();
                if(r.width < 8 || r.height < 8) return false;
                var st = window.getComputedStyle(el);
                return st && st.display !== 'none' && st.visibility !== 'hidden' && st.opacity !== '0';
              }

              function findEditor(){
                var sels = [
                  'rich-textarea div.ql-editor[contenteditable="true"]',
                  'div.ql-editor[contenteditable="true"]',
                  'rich-textarea [contenteditable="true"]',
                  'div.ProseMirror[contenteditable="true"]',
                  '#prompt-textarea',
                  'textarea#prompt-textarea',
                  '[contenteditable="true"][role="textbox"]',
                  '[contenteditable="true"]',
                  'textarea'
                ];
                for(var i=0;i<sels.length;i++){
                  var nodes = document.querySelectorAll(sels[i]);
                  for(var j=nodes.length-1;j>=0;j--){
                    if(isVisible(nodes[j])) return nodes[j];
                  }
                }
                return null;
              }

              function findSendBtn(){
                var sels = [
                  'button.send-button',
                  'button[data-testid="send-button"]',
                  'button[aria-label*="Send message" i]',
                  'button[aria-label*="Send prompt" i]',
                  'button[aria-label="Send Message"]',
                  'button[aria-label="Send"]',
                  'button[aria-label*="Send" i]',
                  'button[aria-label*="Submit" i]',
                  'button[mattooltip*="Send" i]',
                  'form button[type="submit"]'
                ];
                for(var i=0;i<sels.length;i++){
                  var nodes = document.querySelectorAll(sels[i]);
                  for(var j=nodes.length-1;j>=0;j--){
                    var b = nodes[j];
                    if(isVisible(b) && !b.disabled && b.getAttribute('aria-disabled') !== 'true'){
                      var lbl = (b.getAttribute('aria-label') || b.innerText || '').toLowerCase();
                      if(lbl.indexOf('stop') === -1 && lbl.indexOf('mic') === -1 && lbl.indexOf('voice') === -1){
                        return b;
                      }
                    }
                  }
                }
                return null;
              }

              function deepQueryAll(sel, root){
                var out = [];
                var stack = [root || document];
                while(stack.length){
                  var cur = stack.pop();
                  if(!cur) continue;
                  try {
                    var hit = cur.querySelectorAll(sel);
                    for(var i=0;i<hit.length;i++) out.push(hit[i]);
                  } catch(_) {}
                  try {
                    var all = cur.querySelectorAll('*');
                    for(var j=0;j<all.length;j++){
                      if(all[j].shadowRoot) stack.push(all[j].shadowRoot);
                    }
                  } catch(_) {}
                }
                return out;
              }

              function deepText(el){
                if(!el) return '';
                var hasShadow = !!el.shadowRoot;
                if(!hasShadow){
                  try {
                    var all = el.querySelectorAll('*');
                    for(var s=0;s<all.length;s++){
                      if(all[s].shadowRoot){ hasShadow = true; break; }
                    }
                  } catch(_) {}
                }
                if(!hasShadow) return (el.innerText || el.textContent || '').trim();
                var parts = [];
                (function walk(node){
                  if(!node) return;
                  if(node.nodeType === 3){
                    var v = (node.nodeValue || '').trim();
                    if(v) parts.push(v);
                    return;
                  }
                  if(node.nodeType === 1){
                    var tag = node.tagName;
                    if(tag === 'SCRIPT' || tag === 'STYLE' || tag === 'SVG' || tag === 'NOSCRIPT') return;
                    if(node.shadowRoot) walk(node.shadowRoot);
                  }
                  var ch = node.childNodes || [];
                  for(var i=0;i<ch.length;i++) walk(ch[i]);
                })(el);
                return parts.join('\n').trim();
              }

              function stripUiText(txt){
                return String(txt || '')
                  .replace(/\b(thumb_up|thumb_down|refresh|content_copy|more_horiz|more_vert|share|volume_up|edit|redo|check|close|stop|send|mic|add|expand_more|expand_less|keyboard_arrow_down|keyboard_arrow_up|open_in_new|code|tune|auto_awesome)\b/gi, ' ')
                  .replace(/Gemini is AI and can make mistakes\.?/gi, ' ')
                  .replace(/[ \t]+/g, ' ')
                  .replace(/\n{3,}/g, '\n\n')
                  .trim();
              }

              function nodeTurnKey(el, idx){
                if(!el) return 'idx-' + idx;
                try {
                  var direct = (el.getAttribute && (el.getAttribute('data-message-id') || el.getAttribute('data-response-id') || el.id)) || '';
                  if(direct) return direct;
                  var box = el.closest && el.closest('[data-message-id], [data-response-id], .conversation-container[id], model-response[id]');
                  if(box){
                    var bid = box.getAttribute('data-message-id') || box.getAttribute('data-response-id') || box.id || '';
                    if(bid) return bid;
                  }
                } catch(_) {}
                return 'turn-' + idx;
              }

              function isUserPromptNode(el, txt){
                if(!el) return true;
                try {
                  if(el.closest && el.closest('user-query, .user-query, .user-query-container, [data-test-id*="user"], [data-message-author-role="user"], .query-content, form, [contenteditable="true"]')) return true;
                } catch(_) {}
                if(txt && (
                  txt.indexOf('SESSION INIT - Repo:') >= 0 ||
                  txt.indexOf('=== LIVE RENDER /trade') >= 0 ||
                  txt.indexOf('=== PATCH CONTRACT') >= 0 ||
                  txt.indexOf('==== SLICE:') >= 0 ||
                  txt.indexOf('[DEV_HUB SLICE #') >= 0 ||
                  txt.indexOf('[USER INSTRUCTION') >= 0 ||
                  txt.indexOf('Reply ONLY with:') >= 0
                )) return true;
                return false;
              }

              function hasUserChild(el){
                if(!el || !el.querySelector) return false;
                try {
                  return !!el.querySelector('user-query, .user-query, .user-query-container, [data-message-author-role="user"], [contenteditable="true"], textarea');
                } catch(_) { return false; }
              }

              function getAssistantNodes(){
                var host = (location.hostname || '').toLowerCase();
                var sels = [];
                if(host.indexOf('gemini') >= 0){
                  sels = [
                    'model-response',
                    'message-content',
                    '.response-container-content',
                    '.model-response-text',
                    'structured-content-container',
                    '.markdown-main-panel',
                    'response-container',
                    '[data-response-id]',
                    '[data-message-author-role="model"]'
                  ];
                } else if(host.indexOf('claude') >= 0){
                  sels = ['div[data-is-streaming]', '.font-claude-response', '.font-claude-message', '[data-testid="chat-message-content"]'];
                } else if(host.indexOf('chatgpt') >= 0 || host.indexOf('openai') >= 0){
                  sels = ['[data-message-author-role="assistant"]'];
                } else {
                  sels = ['model-response', '[data-message-author-role="assistant"]', '.font-claude-response', 'article'];
                }
                for(var i=0;i<sels.length;i++){
                  var list = deepQueryAll(sels[i], document);
                  if(!list.length) continue;
                  var valid = [];
                  for(var k=0;k<list.length;k++){
                    var clean = stripUiText(deepText(list[k]));
                    if(clean.length >= 2 && !isUserPromptNode(list[k], clean)) valid.push(list[k]);
                  }
                  if(valid.length) return valid;
                }
                var actBtns = deepQueryAll('button[aria-label*="Good response" i], button[aria-label*="Thumbs up" i], button[aria-label*="Helpful" i], button[aria-label*="Redo" i], button[aria-label*="Regenerate" i]', document);
                var fb = [];
                for(var b=0;b<actBtns.length;b++){
                  var branch = actBtns[b];
                  var p = branch.parentElement || (branch.getRootNode && branch.getRootNode().host);
                  for(var depth=0; p && depth<12; depth++){
                    if(p === document.body || p === document.documentElement || p.tagName === 'MAIN') break;
                    var rawPt = deepText(p);
                    var cleanPt = stripUiText(rawPt);
                    var enclosesUser = hasUserChild(p) || isUserPromptNode(p, rawPt);
                    if(enclosesUser){
                      var sib = branch.previousElementSibling;
                      while(sib){
                        var sRaw = deepText(sib);
                        var sClean = stripUiText(sRaw);
                        if(sClean.length >= 2 && !hasUserChild(sib) && !isUserPromptNode(sib, sRaw)){
                          if(fb.indexOf(sib) < 0) fb.push(sib);
                          break;
                        }
                        sib = sib.previousElementSibling;
                      }
                      break;
                    }
                    if(cleanPt.length >= 3){
                      if(fb.indexOf(p) < 0) fb.push(p);
                      break;
                    }
                    branch = p;
                    p = p.parentElement || (p.getRootNode && p.getRootNode().host);
                  }
                }
                return fb;
              }

              function isGenerating(){
                var stopSels = [
                  'button[aria-label*="Stop" i]',
                  'button[aria-label*="Cancel" i]',
                  'button[data-testid="stop-button"]',
                  '[data-is-streaming="true"]',
                  '[aria-busy="true"]',
                  'mat-progress-spinner',
                  'mat-progress-bar',
                  '.stop-icon',
                  '.thinking-indicator'
                ];
                for(var i=0;i<stopSels.length;i++){
                  var hits = deepQueryAll(stopSels[i], document);
                  for(var h=0;h<hits.length;h++){
                    if(isVisible(hits[h])) return true;
                  }
                }
                try {
                  var btns = deepQueryAll('button', document);
                  for(var bi=btns.length-1;bi>=0 && bi>=btns.length-24;bi--){
                    var b = btns[bi];
                    if(!isVisible(b)) continue;
                    var t = (b.innerText || b.getAttribute('aria-label') || '').trim().toLowerCase();
                    if(t === 'stop' || t === 'stop_circle' || t.indexOf('stop response') >= 0 || t.indexOf('stop generating') >= 0){
                      return true;
                    }
                  }
                } catch(_) {}
                return false;
              }

              function extractBestPatch(node){
                var raw = deepText(node);
                if(raw.indexOf(TOK_SPLIT) < 0) return '';
                var codes = deepQueryAll('pre code, pre', node);
                var picked = [];
                for(var i=0;i<codes.length;i++){
                  var t = (codes[i].textContent || '').trim();
                  if(t.indexOf(TOK_SPLIT) >= 0 || t.indexOf('==== FILE:') >= 0){
                    if(picked.indexOf(t) < 0) picked.push(t);
                  }
                }
                var out = picked.length ? picked.join('\n') : raw;
                if(out.indexOf('==== FILE:') < 0){
                  var fm = raw.match(/====\s*FILE:\s*([^\n]+?)\s*====/);
                  if(fm) out = fm[0] + '\n' + out;
                }
                if(out.indexOf(TOK_END_PATCH) < 0){
                  out = out + '\n' + TOK_END_PATCH;
                }
                return out;
              }

              function fireClick(el){
                try { el.scrollIntoView({block:'nearest', inline:'nearest'}); } catch(_) {}
                try { el.dispatchEvent(new PointerEvent('pointerdown', {bubbles:true, cancelable:true})); } catch(_) {}
                try { el.dispatchEvent(new MouseEvent('mousedown', {bubbles:true, cancelable:true})); } catch(_) {}
                try { el.dispatchEvent(new PointerEvent('pointerup', {bubbles:true, cancelable:true})); } catch(_) {}
                try { el.dispatchEvent(new MouseEvent('mouseup', {bubbles:true, cancelable:true})); } catch(_) {}
                try { el.click(); } catch(_) {}
              }

              function writeToEditor(ed, text){
                try { window.focus(); } catch(_) {}
                fireClick(ed);
                try { ed.focus({preventScroll:true}); } catch(_) { try { ed.focus(); } catch(__) {} }

                if(ed.tagName === 'TEXTAREA' || ed.tagName === 'INPUT'){
                  var proto = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value');
                  if(proto && proto.set) proto.set.call(ed, text);
                  else ed.value = text;
                  ed.dispatchEvent(new Event('input', {bubbles:true}));
                  ed.dispatchEvent(new Event('change', {bubbles:true}));
                  return;
                }

                var inserted = false;
                try {
                  var sel = window.getSelection();
                  var range = document.createRange();
                  range.selectNodeContents(ed);
                  sel.removeAllRanges();
                  sel.addRange(range);
                  document.execCommand('delete', false, null);
                  inserted = document.execCommand('insertText', false, text);
                } catch(_) {
                  inserted = false;
                }

                var currentTxt = (ed.innerText || ed.textContent || '').trim();
                if(!inserted || currentTxt.length < Math.min(text.trim().length, 8)){
                  try { ed.classList.remove('ql-blank'); } catch(_) {}
                  while(ed.firstChild) ed.removeChild(ed.firstChild);
                  var lines = text.split('\n');
                  for(var i=0;i<lines.length;i++){
                    var p = document.createElement('p');
                    if(lines[i].length) p.textContent = lines[i];
                    else p.appendChild(document.createElement('br'));
                    ed.appendChild(p);
                  }
                  try { ed.dispatchEvent(new InputEvent('beforeinput', {bubbles:true, cancelable:true, data:text, inputType:'insertText'})); } catch(_) {}
                  try { ed.dispatchEvent(new InputEvent('input', {bubbles:true, data:text, inputType:'insertText'})); } catch(_) {
                    ed.dispatchEvent(new Event('input', {bubbles:true}));
                  }
                  ed.dispatchEvent(new Event('change', {bubbles:true}));
                }
              }

              var ed = findEditor();
              if(!ed){
                if(window.QAiBridge) window.QAiBridge.onErrorCode('AI_INPUT_NOT_FOUND', 'AI input box not found (log in or wait for page load)');
                return;
              }

              // Normalized baseline snapshot (fixes false immediate match against previous PULL/assistant node)
              var baseNodes = getAssistantNodes();
              var baseCount = baseNodes.length;
              var baseLastNode = baseCount ? baseNodes[baseCount - 1] : null;
              var baseLastText = baseLastNode ? stripUiText(deepText(baseLastNode)) : '';
              var baseLastSig = baseLastNode ? nodeTurnKey(baseLastNode, baseCount - 1) : '';

              function isOldBaselineTurn(nodes, latest, txt){
                if(nodes.length > baseCount) return false;
                if(latest === baseLastNode) return true;
                var curSig = nodeTurnKey(latest, nodes.length - 1);
                if(baseLastSig && curSig === baseLastSig && baseLastText && txt === baseLastText) return true;
                if(baseLastText && txt === baseLastText) return true;
                return false;
              }

              function startPassiveLateObserver(reasonTag){
                if(MODE !== 'PATCH') return;
                try { if(window.__Q_AI_PASSIVE){ clearInterval(window.__Q_AI_PASSIVE); window.__Q_AI_PASSIVE = null; } } catch(_) {}
                var passiveStarted = Date.now();
                var pLastLen = 0;
                var pStable = 0;
                var lastSentSig = '';
                if(window.QAiBridge) window.QAiBridge.onDebug('Passive late-arrival observer armed (' + reasonTag + ')');
                window.__Q_AI_PASSIVE = setInterval(function(){
                  if(Date.now() - passiveStarted > PASSIVE_TTL_MS){
                    clearInterval(window.__Q_AI_PASSIVE);
                    window.__Q_AI_PASSIVE = null;
                    return;
                  }
                  var nodes = getAssistantNodes();
                  if(!nodes.length) return;
                  var latest = nodes[nodes.length - 1];
                  var txt = stripUiText(deepText(latest));
                  if(!txt || isOldBaselineTurn(nodes, latest, txt)) return;

                  if(txt.length !== pLastLen){
                    pLastLen = txt.length;
                    pStable = 0;
                  } else {
                    pStable++;
                  }

                  var splitPos = txt.indexOf(TOK_SPLIT);
                  if(splitPos < 0) return;

                  var busyNow = false;
                  try { busyNow = isGenerating(); } catch(_) {}
                  var explicitEnd = END_PATCH_RE.test(txt.slice(splitPos));
                  var settled = !busyNow && pStable >= 4;
                  if(explicitEnd || settled){
                    var patchBody = extractBestPatch(latest);
                    if(patchBody && patchBody.indexOf(TOK_SPLIT) >= 0){
                      var tKey = nodeTurnKey(latest, nodes.length - 1);
                      var sig = tKey + ':' + patchBody.length + ':' + patchBody.slice(0, 48) + ':' + patchBody.slice(-48);
                      if(sig !== lastSentSig){
                        lastSentSig = sig;
                        if(window.QAiBridge) window.QAiBridge.onLatePatch(patchBody, tKey);
                      }
                    }
                  }
                }, 750);
              }

              writeToEditor(ed, PAYLOAD);

              function clickSendAttempt(tries){
                var btn = findSendBtn();
                if(btn){
                  if(window.QAiBridge) window.QAiBridge.onDebug('Clicked Send (' + (btn.getAttribute('aria-label') || btn.tagName) + '), watching ' + MODE + ' (base=' + baseCount + ')');
                  fireClick(btn);
                  startWatcher();
                  return;
                }
                if(tries === 45 || tries === 20){
                  try {
                    ed.focus();
                    ed.dispatchEvent(new InputEvent('input', {bubbles:true, data:' ', inputType:'insertText'}));
                  } catch(_) {}
                }
                if(tries > 0){
                  setTimeout(function(){ clickSendAttempt(tries - 1); }, 100);
                } else {
                  if(window.QAiBridge) window.QAiBridge.onDebug('Send btn not found after 6s; trying Enter key');
                  ed.focus();
                  ed.dispatchEvent(new KeyboardEvent('keydown', {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true, cancelable:true}));
                  ed.dispatchEvent(new KeyboardEvent('keyup', {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true}));
                  setTimeout(function(){
                    var rem = (ed.tagName === 'TEXTAREA' || ed.tagName === 'INPUT')
                      ? (ed.value || '').trim()
                      : (ed.innerText || ed.textContent || '').trim();
                    var btn2 = findSendBtn();
                    if(btn2){
                      fireClick(btn2);
                      startWatcher();
                    } else if(rem.length > 20 && !isGenerating()){
                      startPassiveLateObserver('send-disabled-fallback');
                      if(window.QAiBridge) window.QAiBridge.onErrorCode('AI_STALLED_NO_OUTPUT', 'Prompt filled but Send button stayed disabled');
                    } else {
                      startWatcher();
                    }
                  }, 500);
                }
              }

              function startWatcher(){
                if(window.__Q_AI_POLL){ clearInterval(window.__Q_AI_POLL); window.__Q_AI_POLL = null; }
                var startedAt = Date.now();
                var lastActivityAt = startedAt;
                var lastHeartbeatEmitAt = 0;
                var lastLen = 0;
                var lastNodeCount = baseCount;
                var stableTicks = 0;
                var loggedFirstChunk = false;
                var loggedDomDiag = false;
                var loggedReadyDiag = false;
                var softWarned = false;
                var lastSlowEmitAt = 0;
                var done = false;

                window.__Q_AI_POLL = setInterval(function(){
                  if(done) return;
                  var now = Date.now();
                  var elapsed = now - startedAt;

                  var busy = false;
                  try { busy = isGenerating(); } catch(ge) {
                    if(window.QAiBridge) window.QAiBridge.onDebug('isGenerating err: ' + ge);
                  }

                  var nodes = getAssistantNodes();
                  var hasNewTurn = false;
                  var latest = null;
                  var txt = '';

                  if(nodes.length){
                    latest = nodes[nodes.length - 1];
                    txt = stripUiText(deepText(latest));
                    if(txt && !isOldBaselineTurn(nodes, latest, txt)){
                      hasNewTurn = true;
                    }
                  } else if(!loggedDomDiag && elapsed > 10000){
                    loggedDomDiag = true;
                    var tail = deepText(document.body).slice(-160).replace(/\s+/g, ' ');
                    if(window.QAiBridge) window.QAiBridge.onDebug('DOM diag (10s, 0 nodes) url=' + location.href + ' tail=' + tail);
                  }

                  // Activity-aware heartbeat detection
                  var activityKind = '';
                  if(nodes.length !== lastNodeCount){
                    lastNodeCount = nodes.length;
                    lastActivityAt = now;
                    activityKind = 'NODE_MOUNT';
                  }
                  if(hasNewTurn && txt.length !== lastLen){
                    lastLen = txt.length;
                    stableTicks = 0;
                    lastActivityAt = now;
                    activityKind = 'STREAMING';
                    if(!loggedFirstChunk && txt.length > 15){
                      loggedFirstChunk = true;
                      if(window.QAiBridge) window.QAiBridge.onDebug('Stream started (nodes=' + nodes.length + ', len=' + txt.length + '): ' + txt.slice(0, 90).replace(/\s+/g, ' '));
                    }
                    try { if(window.QAiBridge) window.QAiBridge.onStream(lastLen); } catch(_) {}
                  } else if(hasNewTurn){
                    stableTicks++;
                  }

                  if(busy){
                    lastActivityAt = now;
                    if(!activityKind) activityKind = hasNewTurn ? 'STREAMING' : 'THINKING';
                  }

                  if(activityKind){
                    var wasSlow = softWarned;
                    if(wasSlow) softWarned = false;
                    if(wasSlow || activityKind === 'NODE_MOUNT' || (now - lastHeartbeatEmitAt >= 1200)){
                      lastHeartbeatEmitAt = now;
                      var emitKind = wasSlow ? 'RECOVERED' : activityKind;
                      try { if(window.QAiBridge) window.QAiBridge.onHeartbeat(emitKind, lastLen, busy, elapsed); } catch(_) {}
                    }
                  }

                  var idleMs = now - lastActivityAt;

                  // Soft amber warning (listener stays ALIVE)
                  if(idleMs >= SOFT_WARN_IDLE_MS && idleMs < HARD_STALL_IDLE_MS && elapsed < MAX_CEILING_MS){
                    if(!softWarned || (now - lastSlowEmitAt >= 10000)){
                      softWarned = true;
                      lastSlowEmitAt = now;
                      if(window.QAiBridge) window.QAiBridge.onSlowWarning(Math.round(idleMs / 1000), Math.round(elapsed / 1000), busy);
                    }
                  }

                  // Hard stall only after genuine inactivity OR overall safety ceiling -> hands off to passive late-arrival observer
                  if((idleMs >= HARD_STALL_IDLE_MS && !busy) || elapsed >= MAX_CEILING_MS){
                    done = true;
                    clearInterval(window.__Q_AI_POLL);
                    window.__Q_AI_POLL = null;
                    startPassiveLateObserver(elapsed >= MAX_CEILING_MS ? 'ceiling' : 'inactivity-stall');
                    var why = elapsed >= MAX_CEILING_MS
                      ? ('Exceeded ' + Math.round(MAX_CEILING_MS / 60000) + 'm ceiling (passive late-patch watcher active)')
                      : ('No DOM/stream activity for ' + Math.round(idleMs / 1000) + 's (passive late-patch watcher active)');
                    if(window.QAiBridge) window.QAiBridge.onErrorCode('AI_STALLED_NO_OUTPUT', why);
                    return;
                  }

                  if(!hasNewTurn) return;

                  if(MODE === 'READY'){
                    var readyTxt = txt;
                    if(!/READY\s*\(/i.test(readyTxt) && nodes.length > 1){
                      for(var ri = nodes.length - 2; ri >= 0; ri--){
                        var cand = deepText(nodes[ri]);
                        if(/READY\s*\(/i.test(cand)){ readyTxt = cand; break; }
                      }
                    }
                    var hasReadyParen = /READY\s*\(/i.test(readyTxt);
                    var hasReadyWord  = /\bREADY\b/i.test(readyTxt) && !/weighing|thinking|format/i.test(readyTxt);
                    if((hasReadyParen && (!busy || stableTicks >= 3)) || (!busy && hasReadyWord)){
                      done = true;
                      clearInterval(window.__Q_AI_POLL);
                      window.__Q_AI_POLL = null;
                      if(window.QAiBridge) window.QAiBridge.onReady(readyTxt.slice(0, 400));
                    } else if(!loggedReadyDiag && elapsed > 6000){
                      loggedReadyDiag = true;
                      if(window.QAiBridge) window.QAiBridge.onDebug('READY wait (6s, busy=' + busy + ', ticks=' + stableTicks + ', len=' + readyTxt.length + '): ' + readyTxt.slice(0, 120).replace(/\s+/g, ' '));
                    }
                    return;
                  }

                  if(MODE === 'INFO'){
                    var stillThinking = txt.length < 24 || /^(gemini said\s*)?(thinking|searching|analyzing|loading|show thinking)/i.test(txt);
                    if(!busy && stableTicks >= 12 && elapsed > 2000 && !stillThinking){
                      done = true;
                      clearInterval(window.__Q_AI_POLL);
                      window.__Q_AI_POLL = null;
                      if(window.QAiBridge) window.QAiBridge.onNonPatch(txt.slice(0, 280));
                    }
                    return;
                  }

                  var splitPos = txt.indexOf(TOK_SPLIT);
                  var hasExplicitEndPatch = splitPos >= 0 && END_PATCH_RE.test(txt.slice(splitPos));
                  var hasSettledPatch = splitPos >= 0 && !busy && stableTicks >= 10;

                  if(hasExplicitEndPatch || hasSettledPatch){
                    var patchBody = extractBestPatch(latest);
                    if(patchBody && patchBody.indexOf(TOK_SPLIT) >= 0){
                      done = true;
                      clearInterval(window.__Q_AI_POLL);
                      window.__Q_AI_POLL = null;
                      var tKey = nodeTurnKey(latest, nodes.length - 1);
                      if(window.QAiBridge) window.QAiBridge.onDebug('Patch matched (explicitEnd=' + hasExplicitEndPatch + ', turn=' + tKey + ', len=' + patchBody.length + ')');
                      if(window.QAiBridge) window.QAiBridge.onPatchWithTurn(patchBody, tKey);
                    }
                    return;
                  }

                  var pStartM = PULL_START_RE.exec(txt);
                  var pEndM = pStartM ? PULL_END_RE.exec(txt.slice(pStartM.index + pStartM[0].length)) : null;
                  if(pStartM && pEndM && splitPos < 0){
                    var pullBody = txt.slice(pStartM.index + pStartM[0].length, pStartM.index + pStartM[0].length + pEndM.index).trim();
                    done = true;
                    clearInterval(window.__Q_AI_POLL);
                    window.__Q_AI_POLL = null;
                    if(window.QAiBridge) window.QAiBridge.onPull(pullBody);
                    return;
                  }

                  var hasPartialContract = txt.indexOf('==== FILE:') >= 0 || PULL_START_RE.test(txt) || txt.indexOf('```') >= 0;
                  var looksThinking = txt.length < 48 || hasPartialContract || /\b(thinking|searching|analyzing|loading|show thinking|finding where|looking for|weighing|checking|inspecting|reading|reviewing|locating|preparing|generating|let me)\b/i.test(txt.slice(0, 260));
                  if(!busy && stableTicks >= 80 && elapsed > 12000 && !looksThinking){
                    done = true;
                    clearInterval(window.__Q_AI_POLL);
                    window.__Q_AI_POLL = null;
                    startPassiveLateObserver('non-patch-settle');
                    if(window.QAiBridge) window.QAiBridge.onDebug('Settled non-patch reply (' + txt.length + 'c) -> passive observer armed');
                    if(window.QAiBridge) window.QAiBridge.onNonPatch(txt.slice(0, 280));
                  }
                }, 150);
              }

              setTimeout(function(){ clickSendAttempt(60); }, 40);
            })();
        """.trimIndent()

        mainHandler.post { webView.evaluateJavascript(js, null) }
    }

    @JavascriptInterface
    fun onReady(reply: String) {
        Log.i(WATCH_TAG, "AI_READY chars=${reply.length}")
        mainHandler.post { onReadyDetected(reply) }
    }

    @JavascriptInterface
    fun onPull(rawSpecs: String) {
        val specs = rawSpecs.lines()
            .map { it.trim().removePrefix("-").removePrefix("*").trim() }
            .filter { it.isNotEmpty() && !it.startsWith("```") }
        Log.i(WATCH_TAG, "AI_PULL specs=$specs")
        mainHandler.post { onPullDetected(specs) }
    }

    @JavascriptInterface
    fun onPatch(rawPatch: String) {
        onPatchWithTurn(rawPatch, "legacy")
    }

    @JavascriptInterface
    fun onPatchWithTurn(rawPatch: String, turnKey: String) {
        Log.i(WATCH_TAG, "AI_PATCH_CAPTURED turn=$turnKey chars=${rawPatch.length}")
        mainHandler.post { onPatchDetected(rawPatch, turnKey) }
    }

    @JavascriptInterface
    fun onLatePatch(rawPatch: String, turnKey: String) {
        Log.i(WATCH_TAG, "LATE_PATCH_CAPTURED turn=$turnKey chars=${rawPatch.length}")
        mainHandler.post { onLatePatchDetected(rawPatch, turnKey) }
    }

    @JavascriptInterface
    fun onSlowWarning(idleSec: Int, totalSec: Int, generating: Boolean) {
        Log.w(WATCH_TAG, "SLOW_WARNING idleSec=$idleSec totalSec=$totalSec generating=$generating")
        mainHandler.post { onSlowWarning.invoke(idleSec, totalSec, generating) }
    }

    @JavascriptInterface
    fun onHeartbeat(kind: String, charCount: Int, generating: Boolean, elapsedMs: Long) {
        Log.d(WATCH_TAG, "HEARTBEAT kind=$kind chars=$charCount gen=$generating elapsedMs=$elapsedMs")
        mainHandler.post { onHeartbeat.invoke(kind, charCount, generating, elapsedMs) }
    }

    @JavascriptInterface
    fun onNonPatch(preview: String) {
        Log.w(WATCH_TAG, "NON_PATCH_REPLY preview=${preview.replace('\n', ' ').take(120)}")
        mainHandler.post { onNonPatchReply(preview) }
    }

    @JavascriptInterface
    fun onStream(charCount: Int) {
        mainHandler.post { onStreamProgress(charCount) }
    }

    @JavascriptInterface
    fun onDebug(msg: String) {
        Log.d(TAG, msg)
        Log.d(WATCH_TAG, msg)
    }

    @JavascriptInterface
    fun onError(reason: String) {
        onErrorCode("AI_STALLED_NO_OUTPUT", reason)
    }

    @JavascriptInterface
    fun onErrorCode(code: String, reason: String) {
        Log.w(WATCH_TAG, "BRIDGE_ERROR code=$code reason=$reason")
        mainHandler.post { onBridgeError(code, reason) }
    }
}