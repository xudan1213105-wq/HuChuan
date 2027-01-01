'use strict';
const $ = id => document.getElementById(id);
let known = '', fileVersion = '';
const queue = [];
let current = null, online = false, paired = false, generation = 0, lastList = '';
let filesPoll = null, notesPoll = null, textSend = null;
let textResult = '', textWarning = '';
const POLL_MS = 6500, SESSION_MS = 15000, UPLOAD_IDLE_MS = 60000, SAVE_WAIT_MS = 120000;
function textStatus() {
  $('textStatus').textContent = [textResult, textWarning].filter(Boolean).join(' · ');
}
function updateSendButton() {
  $('sendText').disabled = !paired || !!textSend || !$('draft').value.trim();
}
function showTransfer(visible) {
  $('pairing').hidden = $('brand').hidden = visible;
  $('peer').hidden = $('leave').hidden = $('transfer').hidden = !visible;
  updateSendButton();
}
let key = location.hash.slice(1);
if (location.hash) history.replaceState(null, '', '/');
async function sessionPost(path, headers = {}) {
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), SESSION_MS);
  try {
    return await fetch('/api/' + path, {
      method:'POST', headers:{'X-HuChuan':'1', ...headers}, signal:controller.signal
    });
  } finally {
    clearTimeout(timeout);
  }
}
const size = n => {
  const i = Math.min(4, Math.floor(Math.log(Math.max(n, 1)) / Math.log(1024)));
  return (n / (1024 ** i)).toFixed(i === 0 ? 0 : 1) + ' ' + ['B','KB','MB','GB','TB'][i];
};
function element(type, cls, text) {
  const el = document.createElement(type);
  if (cls) el.className = cls;
  if (text) el.textContent = text;
  return el;
}
function row(file) {
  const ext = file.name.split('.').pop();
  const badge = file.name.includes('.') && /^[a-z0-9]{1,5}$/i.test(ext) ? ext.toUpperCase() : '文件';
  const li = element('li'), info = element('div','info'), name = element('div', '', file.name);
  const meta = element('small','',size(file.size));
  info.append(name,meta);
  li.append(element('span','badge',badge),info);
  return {li,info,meta,name};
}
function render(files) {
  const signature = JSON.stringify(files);
  if (lastList === signature) return;
  lastList = signature;
  $('count').textContent = files.length || '';
  $('empty').hidden = !!files.length;
  $('downloadHint').hidden = !files.length;
  $('downloads').replaceChildren();
  for (const file of files) {
    const {li,meta} = row(file);
    if (file.unavailable) {
      meta.className = 'error';
      meta.textContent = '源文件已变动或无法读取，请在电脑上移除后重新添加。';
      $('downloads').append(li);
      continue;
    }
    const save = element('a','save','下载');
    save.href = '/api/get/' + file.id;
    save.download = file.name;
    save.setAttribute('aria-label','下载 ' + file.name);
    li.append(save);
    $('downloads').append(li);
  }
}
function showPairing(message) {
  known = fileVersion = ''; $('notes').replaceChildren();
  generation++;
  paired = online = false;
  filesPoll?.abort(); notesPoll?.abort(); textSend?.abort();
  filesPoll = notesPoll = textSend = null;
  textResult = textWarning = '';
  textStatus();
  queue.length = 0;
  const old = current;
  current = null;
  old?.abort();
  $('downloads').replaceChildren();
  $('uploads').replaceChildren();
  $('uploadCount').textContent = '';
  lastList = '';
  showTransfer(false);
  $('leave').disabled = false;
  $('pin').value = '';
  $('error').textContent = message;
  document.title = '互传 · 连接电脑';
}
// Polls are independent: a slow text request cannot delay a file list or the sender.
async function refreshNotes() {
  if (!paired || notesPoll) return;
  const started = generation;
  const controller = notesPoll = new AbortController();
  const timeout = setTimeout(() => controller.abort(), POLL_MS);
  try {
    const res = await fetch('/api/text?known=' + encodeURIComponent(known), {signal:controller.signal});
    if (started !== generation) return;
    if (res.status === 401) return showPairing('连接已断开，请重新配对。');
    if (res.status === 200) {
      const list = await res.json();
      if (started !== generation) return;
      $('notes').replaceChildren(...list.map(noteRow));
      known = list[0]?.id || '';
    } else if (res.status !== 204) throw Error();
    if (textWarning) { textWarning = ''; textStatus(); }
  } catch {
    if (started !== generation) return;
    textWarning = '文字同步暂时中断，正在重试…';
    textStatus();
  } finally {
    clearTimeout(timeout);
    if (notesPoll === controller) notesPoll = null;
  }
}
async function refresh() {
  const wasPaired = paired;
  if (wasPaired) void refreshNotes();
  if (filesPoll) return;
  const started = generation;
  const controller = filesPoll = new AbortController();
  const timeout = setTimeout(() => controller.abort(), POLL_MS);
  try {
    const query = fileVersion ? '?known=' + encodeURIComponent(fileVersion) : '';
    const res = await fetch('/api/files' + query,{signal:controller.signal});
    if (started !== generation) return;
    if (res.status === 401) return showPairing(paired ? '连接已断开，请重新配对。' : '');
    if (!res.ok) throw Error();
    const data = res.status === 204 ? null : await res.json();
    if (started !== generation) return;
    if (!data && !fileVersion) throw Error();
    paired = online = true;
    if (!wasPaired) showTransfer(true);
    $('status').textContent = '已连接';
    $('status').className = '';
    if (data) {
      $('computer').textContent = data.computer;
      document.title = '互传 · ' + data.computer;
      render(data.files);
      fileVersion = data.version || '';
    }
    pump();
    if (!wasPaired) void refreshNotes();
  } catch {
    if (started !== generation) return;
    online = false;
    $('status').textContent = '无法连接，正在重试…';
    $('status').className = 'off';
    $('error').textContent = '无法连接，请检查网络或重新扫码。';
  } finally {
    clearTimeout(timeout);
    if (filesPoll === controller) filesPoll = null;
  }
}
async function pair(proof) {
  $('connect').disabled = true;
  $('connect').textContent = '连接中…';
  $('error').textContent = '';
  try {
    const res = await sessionPost('pair', {'X-Pair':proof});
    if (res.ok || res.status === 409) await refresh();
    if (paired) return;
    if (res.ok) {
      $('error').textContent = '电脑已受理配对，暂未确认连接。请检查网络后刷新页面。';
      return;
    }
    $('error').textContent = ({409:'已有设备连接，请先在电脑端断开。',429:'尝试次数过多，请稍后再试或重新扫码。',401:'配对码错误或已过期，请查看电脑上的新码。'})[res.status] || '无法完成配对，请使用系统浏览器重新扫码。';
  } catch (error) {
    $('error').textContent = error?.name === 'AbortError'
      ? '配对超时，请检查网络后刷新页面或重新扫码。'
      : '连接失败，请确认电脑和手机在同一局域网。';
  }
  finally { $('connect').disabled = false; $('connect').textContent = '连接'; }
}
$('pin').onpaste = e => {
  const pin = e.clipboardData?.getData('text').replace(/\s/g, '');
  if (/^[0-9]{6}$/.test(pin)) {
    e.preventDefault();
    $('pin').value = pin;
  }
};
$('form').onsubmit = e => {
  e.preventDefault();
  if (!$('connect').disabled) pair($('pin').value);
};
$('leave').onclick = async () => {
  if ($('leave').disabled) return;
  if ((current || queue.length) && !confirm('断开会取消正在发送的文件，确定断开？')) return;
  const started = generation;
  $('leave').disabled = true;
  try {
    const res = await sessionPost('leave');
    if (started !== generation) return;
    if (!res.ok && res.status !== 401) throw Error();
    showPairing('');
  } catch (error) {
    if (started === generation) alert(error?.name === 'AbortError'
      ? '断开请求超时，请重试或在电脑上断开。' : '未能断开，请在电脑上操作。');
  } finally {
    if (started === generation) $('leave').disabled = false;
  }
};
$('refresh').onclick = async () => {
  $('refresh').textContent = '刷新中…'; await refresh();
  setTimeout(() => { $('refresh').textContent = '刷新'; },400);
};
function enqueue(file, retryId = '') {
  // getRandomValues works on LAN HTTP as well as HTTPS. A new selection,
  // even of the same file, is distinct from retrying an existing operation.
  const operation = retryId || Array.from(crypto.getRandomValues(new Uint8Array(16)),
    byte => byte.toString(16).padStart(2, '0')).join('');
  const item = {...row(file), file, operation, checking:!!retryId,
    progress:element('progress'), cancel:element('button','link','取消')};
  item.progress.max = 1;
  item.progress.value = 0;
  item.info.append(item.progress);
  item.meta.textContent = size(file.size) + ' · 等待发送';
  item.li.append(item.cancel);
  item.cancel.onclick = () => {
    const i = queue.indexOf(item);
    if (i >= 0) {
      queue.splice(i,1);
      item.li.remove();
      $('uploadCount').textContent = $('uploads').childElementCount || '';
    }
    else item.request?.abort();
  };
  const list = $('uploads');
  // Keep the active transfer above later selections in the scrollable list.
  list.insertBefore(item.li, list.children[current ? 1 : 0] || null);
  $('uploadCount').textContent = list.childElementCount;
  queue.push(item);
}
function pump() {
  if (!paired || !online || current || !queue.length) return;
  const item = queue.shift();
  const {file, li, meta, progress, cancel, name, operation, checking} = item;
  $('uploads').prepend(li);
  const xhr = current = item.request = new XMLHttpRequest();
  const started = generation;
  if (checking) {
    xhr.open('GET','/api/upload/' + operation);
    xhr.timeout = POLL_MS;
    meta.textContent = size(file.size) + ' · 正在确认上次发送结果';
  } else {
    xhr.open('POST','/api/upload');
    xhr.setRequestHeader('X-HuChuan','1');
    xhr.setRequestHeader('X-Transfer-Id',operation);
    xhr.setRequestHeader('X-File-Name',encodeURIComponent(file.name));
    xhr.setRequestHeader('Content-Type','application/octet-stream');
    meta.textContent = size(file.size) + ' · 发送中';
  }
  xhr.responseType = 'json';
  // Never set a total timeout on a POST: a large file can be making steady
  // progress for hours. Only advancing bytes renew the inactivity timer.
  let watchdog, sent = 0, saving = false, aborted = false, expired = '';
  const active = () => current === xhr && generation === started;
  function arm() {
    clearTimeout(watchdog);
    watchdog = setTimeout(() => {
      if (!active()) return;
      expired = saving ? '等待电脑保存超时' : '发送长时间无进展';
      xhr.abort();
    }, saving ? SAVE_WAIT_MS : UPLOAD_IDLE_MS);
  }
  function waitForSave() {
    if (!active() || saving) return;
    saving = true;
    progress.value = 1;
    meta.textContent = size(file.size) + ' · 电脑保存中…';
    arm();
  }
  if (!checking) {
    xhr.upload.onprogress = e => {
      if (!active() || saving || e.loaded <= sent) return;
      sent = e.loaded;
      const total = e.lengthComputable && e.total ? e.total : file.size;
      if (sent >= total) return waitForSave();
      arm();
      progress.value = sent / total;
      meta.textContent = size(file.size) + ' · ' + Math.floor(progress.value * 100) + '%';
    };
    xhr.upload.onload = waitForSave;
    if (file.size === 0) waitForSave(); else arm();
  }
  xhr.onabort = () => { aborted = true; };
  xhr.onloadend = () => {
    clearTimeout(watchdog);
    if (!active()) return;
    current = item.request = null;
    if (xhr.status === 401) return showPairing('连接已断开，请重新配对。');
    // A 404 may mean an older server without receipts, or an expired entry.
    // Never infer that the previous upload did not reach disk.
    if (checking && !aborted && xhr.status === 404 &&
        confirm('电脑没有返回上次的保存记录，可能是旧版本或记录已过期。请先检查接收文件夹。仍要重新发送「'+file.name+'」吗？可能产生重复文件。')) {
      if (started !== generation) return;
      item.checking = false;
      meta.textContent = size(file.size) + ' · 等待发送';
      queue.unshift(item);
      pump();
      return;
    }
    progress.remove();
    if (xhr.status === 200 && xhr.response?.name && xhr.response.size === file.size) {
      name.textContent = xhr.response.name;
      meta.className = 'good';
      meta.textContent = size(file.size) + ' · 电脑已接收';
      cancel.remove();
    } else {
      meta.className = 'error';
      const issue = expired || (aborted ? '已停止' : '');
      const uncertain = '结果未确认，重试时会先查询保存记录';
      meta.textContent = issue ? issue + ' · ' + uncertain : ({
        400:'文件信息无效，请重新选择文件',
        409:checking ? '电脑仍在处理，稍后再重试' : '传输中断或电脑正忙，重试时会先查询保存记录',
        413:'单个文件上限为 64 GiB',
        507:'请检查电脑保存目录和磁盘空间'
      })[xhr.status] || uncertain;
      cancel.textContent = '重试';
      cancel.onclick = () => {
        if (started !== generation || !paired) return;
        cancel.disabled = true;
        li.remove(); enqueue(file, operation); pump();
      };
    }
    pump();
  };
  try { xhr.send(checking ? null : file); }
  catch { xhr.onloadend(); }
}
for (const [button,input] of [['select','file'],['gallery','media']]) {
  $(button).onclick = () => $(input).click();
  $(input).onchange = () => {
    if (paired) for (const file of $(input).files) enqueue(file);
    $('uploads').scrollTop = 0;
    $(input).value = '';
    pump();
  };
}
async function start() {
  $('connect').disabled = true;
  if (/^[a-fA-F0-9]{48}$/.test(key)) await pair(key);
  else await refresh();
  key = '';
  $('connect').disabled = false;
  setInterval(() => { if (paired && !document.hidden) refresh(); },2200);
  document.addEventListener('visibilitychange', () => { if (!document.hidden && paired) refresh(); });
}
start();
function noteRow(note){
  const box=element('article'), copy=element('button','link','复制全文'), body=element('textarea');
  const caption=element('div','heading',note.fromPhone?'来自手机':'来自电脑');
  caption.append(copy);
  body.readOnly=true;
  body.setAttribute('aria-label',note.fromPhone?'手机发出的文字':'电脑发来的文字');
  body.value=note.text;
  copy.onclick=async()=>{
    try {
      if(navigator.clipboard) await navigator.clipboard.writeText(note.text);
      else {body.focus();body.select();if(!document.execCommand('copy')) throw Error();}
      copy.textContent='已复制';
    } catch {body.focus();body.select();copy.textContent='请手动复制';}
  };
  box.append(caption,body);
  return box;
}
$('draft').oninput = () => {
  if (textResult === '已发送') { textResult = ''; textStatus(); }
  updateSendButton();
};
$('draft').onkeydown = e => {
  if ((e.ctrlKey || e.metaKey) && e.key === 'Enter' && !e.isComposing) {
    e.preventDefault();
    if (!e.repeat) $('sendText').click();
  }
};
$('sendText').onclick = async () => {
  const text = $('draft').value, started = generation;
  if (!paired || textSend || !text.trim()) return;
  const controller = textSend = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 30000);
  $('sendText').disabled = true;
  textResult = '正在发送…'; textStatus();
  try {
    const result = await fetch('/api/text', {method:'POST',headers:{'X-HuChuan':'1'},body:text,signal:controller.signal});
    if (started !== generation) return;
    if (result.status === 401) return showPairing('连接已断开，请重新配对。');
    if (result.ok) {
      if ($('draft').value === text) $('draft').value = '';
      textResult = '已发送';
      void refreshNotes();
    } else textResult = result.status === 413 ? '超过 1 MiB，请拆分' : '发送失败，请检查连接';
  } catch {
    if (started === generation) textResult = '结果未确认，请先核对文字记录再重发';
  } finally {
    clearTimeout(timeout);
    if (textSend === controller) {
      textSend = null;
      updateSendButton();
      textStatus();
    }
  }
};
