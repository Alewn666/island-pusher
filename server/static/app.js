/* IslandPusher 后台交互 */
function $(id){return document.getElementById(id)}
function esc(s){return String(s==null?'':s).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))}
async function api(url,opt){
  const r=await fetch(url,opt);
  if(r.status===401){location.href='/login';throw Error('unauthorized')}
  return r.json();
}

let MSGS=[],TASKS=[],DEVICES=[],OTAS=[];

function taskDesc(t){
  const m=MSGS.find(x=>x.id===t.message_id);
  const mn=m?m.title:'(消息已删)';
  const dv=t.device_token==='*'?'全部设备':t.device_token;
  switch(t.kind){
    case 'once':return mn+' → '+dv+' · '+new Date(t.at_ts*1000).toLocaleString('zh-CN');
    case 'daily':return mn+' → '+dv+' · 每天 '+t.time;
    case 'weekly':return mn+' → '+dv+' · 每周'+(['一','二','三','四','五','六','日'][(t.weekday||1)-1]||'?')+' '+t.time;
    case 'interval':return mn+' → '+dv+' · 每 '+t.interval_min+' 分钟';
    case 'cron':return mn+' → '+dv+' · cron '+t.cron;
    default:return mn;
  }
}

function render(){
  $('dev-list').innerHTML=DEVICES.length?DEVICES.map(d=>
    '<div class="row"><div><div class="t">🏝️ '+esc(d.name||'未命名设备')+'</div>'+
    '<div class="d">'+esc(d.model||'')+' · token <code>'+esc(d.token.slice(0,10))+'…</code><br>'+
    '<span class="tag '+(d.island?'island':'')+'">'+(d.island?'支持超级岛':'未检测到岛')+'</span> '+
    '<span class="tag">焦点协议 v'+(d.focus_ver||0)+'</span><br>最近活跃 '+new Date(d.last_seen*1000).toLocaleString('zh-CN')+'</div></div>'+
    '<div class="acts"><button class="btn ghost sm" onclick="delDev(\''+esc(d.token)+'\')">删除</button></div></div>'
  ).join(''):'<div class="empty">暂无设备，安装 App 后在设置里填服务端地址和 token</div>';

  $('msg-list').innerHTML=MSGS.length?MSGS.map(m=>
    '<div class="row"><div><div class="t">'+esc(m.title)+'</div><div class="d">'+(esc(m.content)||'<i>无正文</i>')+'</div></div>'+
    '<div class="acts"><button class="btn ghost sm" onclick="openMsg('+m.id+')">编辑</button>'+
    '<button class="btn danger sm" onclick="delMsg('+m.id+')">删除</button></div></div>'
  ).join(''):'<div class="empty">暂无消息模板</div>';

  $('task-list').innerHTML=TASKS.length?TASKS.map(t=>
    '<div class="row"><div><div class="t">'+esc(t.name)+' '+(t.enabled?'':'<span class="tag">已停用</span>')+'</div>'+
    '<div class="d">'+esc(taskDesc(t))+'</div></div><div class="acts">'+
    '<button class="btn ok sm" onclick="fireTask('+t.id+')">立即发送</button>'+
    '<button class="btn ghost sm" onclick="toggleTask('+t.id+')">'+(t.enabled?'停用':'启用')+'</button>'+
    '<button class="btn ghost sm" onclick="openTask('+t.id+')">编辑</button>'+
    '<button class="btn danger sm" onclick="delTask('+t.id+')">删除</button></div></div>'
  ).join(''):'<div class="empty">暂无任务</div>';

  $('st-devices').textContent=DEVICES.length;
  $('st-msgs').textContent=MSGS.length;
  $('st-tasks').textContent=TASKS.length;

  const fmtSize=n=>n>=1048576?(n/1048576).toFixed(2)+' MB':(n/1024).toFixed(0)+' KB';
  $('ota-list').innerHTML=OTAS.length?OTAS.map(o=>
    '<div class="row"><div><div class="t">v'+esc(o.version_name)+' <span class="tag">code '+o.version_code+'</span>'+
    (o.is_latest?' <span class="tag on">当前发布</span>':'')+'</div>'+
    '<div class="d">'+esc(o.filename)+' · '+fmtSize(o.size||0)+' · 下载 '+o.downloads+' 次<br>'+
    'SHA256 <code>'+esc((o.sha256||'').slice(0,16))+'…</code>'+
    (o.notes?'<br>说明：'+esc(o.notes):'')+'<br>上传于 '+new Date(o.created*1000).toLocaleString('zh-CN')+'</div></div>'+
    '<div class="acts"><a class="btn ghost sm" href="/ota/download/'+encodeURIComponent(o.filename)+'">下载</a>'+
    '<button class="btn danger sm" onclick="delOta('+o.id+')">删除</button></div></div>'
  ).join(''):'<div class="empty">还没有上传过 APK，上传后 App 即可在线升级</div>';
}

async function load(){
  try{
    const [ms,ts,dv,st,ot]=await Promise.all([
      api('/api/admin/messages'),api('/api/admin/tasks'),
      api('/api/admin/devices'),api('/api/admin/stats'),api('/api/admin/ota')]);
    MSGS=ms.items;TASKS=ts.items;DEVICES=dv.items;OTAS=ot.items;
    $('st-sent').textContent=st.sent;
    render();
  }catch(e){$('conn').textContent='● 连接失败';$('conn').style.color='#ff6b6b'}
}

function closeM(id){$(id).classList.remove('show')}
function openMsg(id){
  const m=MSGS.find(x=>x.id===id)||{};
  $('m-id').value=m.id||'';$('m-title').value=m.title||'';$('m-content').value=m.content||'';
  $('m-icon').value=m.icon||'';$('m-timeout').value=m.timeout||60;
  $('m-island-timeout').value=m.island_timeout||60;
  $('msg-title-h').textContent=id?'编辑消息':'新建消息';
  $('msg-modal').classList.add('show');
}
async function saveMsg(){
  const d={id:$('m-id').value||null,title:$('m-title').value,content:$('m-content').value,
    icon:$('m-icon').value,timeout:$('m-timeout').value,island_timeout:$('m-island-timeout').value};
  if(!d.title){alert('请填标题');return}
  await api('/api/admin/messages',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(d)});
  closeM('msg-modal');load();
}
async function delMsg(id){if(!confirm('删除该消息？'))return;await api('/api/admin/messages/'+id,{method:'DELETE'});load()}

function kindChange(){
  const k=$('t-kind').value,box=$('t-extra');
  const inp=(id,label,val,type)=>'<label>'+label+'</label><input id="'+id+'" type="'+(type||'text')+'" value="'+val+'">';
  if(k==='once')box.innerHTML=inp('t-at','发送时间','','datetime-local');
  else if(k==='daily')box.innerHTML=inp('t-time','每天时间(HH:MM)','09:00');
  else if(k==='weekly')box.innerHTML='<label>星期</label><select id="t-weekday">'+
    ['一','二','三','四','五','六','日'].map((x,i)=>'<option value="'+(i+1)+'">周'+x+'</option>').join('')+
    '</select>'+inp('t-time','时间(HH:MM)','09:00');
  else if(k==='interval')box.innerHTML=inp('t-interval','间隔分钟',60,'number');
  else box.innerHTML=inp('t-cron','Cron(分 时 日 月 周)','0 9 * * 1-5');
}
function openTask(id){
  const t=TASKS.find(x=>x.id===id)||{};
  $('t-id').value=t.id||'';$('t-name').value=t.name||'';
  $('t-msg').innerHTML=MSGS.map(m=>'<option value="'+m.id+'" '+(m.id===t.message_id?'selected':'')+'>'+esc(m.title)+'</option>').join('');
  $('t-device').innerHTML='<option value="*">全部设备</option>'+DEVICES.map(d=>
    '<option value="'+esc(d.token)+'" '+(d.token===t.device_token?'selected':'')+'>'+esc(d.name||d.token.slice(0,10))+'</option>').join('');
  if(t.device_token&&t.device_token!=='*')$('t-device').value=t.device_token;
  $('t-kind').value=t.kind||'daily';kindChange();
  if(t.kind==='once'&&t.at_ts)$('t-at').value=new Date(t.at_ts*1000).toISOString().slice(0,16);
  if(t.time)$('t-time').value=t.time;
  if(t.weekday)$('t-weekday').value=t.weekday;
  if(t.interval_min)$('t-interval').value=t.interval_min;
  if(t.cron)$('t-cron').value=t.cron;
  $('task-title-h').textContent=id?'编辑任务':'新建任务';
  $('task-modal').classList.add('show');
}
async function saveTask(){
  const k=$('t-kind').value;
  const d={id:$('t-id').value||null,name:$('t-name').value,message_id:$('t-msg').value,
    device_token:$('t-device').value,kind:k,enabled:1};
  if(!d.name){alert('请填任务名');return}
  if(k==='once')d.at_ts=Math.floor(new Date($('t-at').value).getTime()/1000);
  if(k==='daily'||k==='weekly')d.time=$('t-time').value;
  if(k==='weekly')d.weekday=$('t-weekday').value;
  if(k==='interval')d.interval_min=$('t-interval').value;
  if(k==='cron')d.cron=$('t-cron').value;
  await api('/api/admin/tasks',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(d)});
  closeM('task-modal');load();
}
async function delTask(id){if(!confirm('删除任务？'))return;await api('/api/admin/tasks/'+id,{method:'DELETE'});load()}
async function toggleTask(id){await api('/api/admin/tasks/'+id+'/toggle',{method:'POST'});load()}
async function fireTask(id){const r=await api('/api/admin/tasks/'+id+'/fire',{method:'POST'});alert('已入队 '+r.devices+' 台设备，客户端下次轮询即可收到')}
async function delDev(token){if(!confirm('删除设备？'))return;await api('/api/admin/devices/'+encodeURIComponent(token),{method:'DELETE'});load()}

async function uploadOta(){
  const f=$('ota-file').files[0];
  if(!f){alert('请选择 APK 文件');return}
  const fd=new FormData();
  fd.append('apk',f);
  fd.append('notes',$('ota-notes').value||'');
  $('ota-list').innerHTML='<div class="empty">正在上传并校验…</div>';
  try{
    const r=await api('/api/admin/ota/upload',{method:'POST',body:fd});
    if(!r.ok){alert('上传失败：'+(r.error||'未知错误'))}
    else{
      alert('已发布 v'+r.version_name+'（code '+r.version_code+'）');
      $('ota-file').value='';$('ota-notes').value='';
    }
  }catch(e){alert('上传失败：'+e.message)}
  load();
}
async function delOta(id){if(!confirm('删除该版本？删除后未升级的设备将无法下载它。'))return;await api('/api/admin/ota/'+id,{method:'DELETE'});load()}

load();setInterval(load,15000);
