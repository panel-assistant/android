// ha-paneld info page — live performance, responsiveness and learned proximity status.
// Served as a static asset (linted by CI: `node --check`) rather than embedded in a Kotlin
// string, so syntax errors (e.g. an apostrophe in a single-quoted string) are caught at build.
var cpuH=[],ramH=[],gpuH=[],MAX=120,perfMode='',topMode='cpu',topCpu=null,topRam=null;  // ~4 min at 2s
var TOP_PROCESS_MEMORY_FALLBACK_POLLS=12,topProcessMemoryPolls=0,topProcessMemoryPopulated=false;
var i18nText=window.HaI18n.t;
// The camera source is already satisfied on a panel that has no camera card: the server omits the card
// on a board whose profile declares no camera, and a source that can never report would stall the
// remembered card sizes for every other card on the page.
var cardSizeSources={info:document.body.getAttribute('data-hydrate')!=='1'&&document.body.getAttribute('data-hydrate')!=='cold',perf:false,topProcesses:false,sensors:false,inspect:false,camera:!document.getElementById('camtbl')};
function cardSizeSourcesReady(){return cardSizeSources.info&&cardSizeSources.perf&&cardSizeSources.topProcesses&&cardSizeSources.sensors&&cardSizeSources.inspect&&cardSizeSources.camera;}
function settleCardSizeMemory(){if(cardSizeSourcesReady()&&window.CardSizeMemory)window.CardSizeMemory.settle('dashboard-cards',1200);}
function cardSizeSourceReady(source){if(cardSizeSources[source])return;cardSizeSources[source]=true;settleCardSizeMemory();}
// A successful /perf response does not mean Top processes is ready. After a service restart its CPU
// ranking needs two heavy sampler passes (~10s apart); releasing the remembered card height on the
// first null response collapses the masonry, then expands it again when rows arrive. Keep the hint until
// rows exist, with a bounded successful-poll fallback for panels that cannot produce a ranking.
function topProcessMemoryReady(top){
 var populated=Array.isArray(top)&&top.length>0;
 if(populated&&!topProcessMemoryPopulated){topProcessMemoryPopulated=true;
  if(cardSizeSources.topProcesses)settleCardSizeMemory();else cardSizeSourceReady('topProcesses');return;}
 if(!cardSizeSources.topProcesses&&++topProcessMemoryPolls>=TOP_PROCESS_MEMORY_FALLBACK_POLLS)cardSizeSourceReady('topProcesses');
}
// Reconcile a key/value table IN PLACE — stable DOM + textContent, never innerHTML. Rebuilding innerHTML
// each poll destroyed the scroll-anchor nodes (the page jumped) and thrashed layout; updating text on
// persistent nodes lets the browser hold scroll position and skips reflow. rows=[{label,val,suf,col,bold}].
function paint(id,rows){
 var t=document.getElementById(id); if(!t)return;
 if(!t._p){t.textContent='';t._p=true;}            // drop the server-rendered placeholder once, then reuse
 for(var i=0;i<rows.length;i++){var r=rows[i],tr=t.children[i];
  if(!tr){tr=document.createElement('tr');tr.appendChild(document.createElement('th'));
   var td=document.createElement('td');td.appendChild(document.createElement('span'));
   td.appendChild(document.createTextNode(' '));var s=document.createElement('span');s.style.color='var(--dim)';
   td.appendChild(s);tr.appendChild(td);t.appendChild(tr);}
  var th=tr.children[0],v=tr.children[1].children[0],sf=tr.children[1].children[1];
  if(th.textContent!==r.label)th.textContent=r.label;
  if(v.textContent!==r.val)v.textContent=r.val;
  v.style.color=r.col||'';v.style.fontWeight=r.bold?'600':'';
  var suf=r.suf||'';if(sf.textContent!==suf)sf.textContent=suf;
  tr.children[1].title=r.val+(suf?' '+suf:'');}            // full value on hover (cells truncate)
 while(t.children.length>rows.length)t.removeChild(t.lastChild);
}
// Top-processes: persistent header + reconciled data rows (or a single muted message row).
var perfSeen=false,perfRender=false;
// Why the list is empty: nothing read yet, no helper answer, or an older helper that ranks CPU only.
function topEmptyText(){
 if(!perfSeen)return i18nText('dashboard.status.sampling','sampling…');
 if(topMode==='ram'&&(perfRender||(topCpu&&topCpu.length)))return i18nText('dashboard.top_processes.ram_unavailable','Memory use by process is not available from this panel\'s helper. Select CPU for the other list.');
 return perfRender?i18nText('dashboard.status.sampling','sampling…'):i18nText('dashboard.top_processes.needs_root','No process list yet. It needs the panel\'s helper, which has not answered. The dashboard works without it.');
}
function paintTop(top){
 var t=document.getElementById('topproc');
 if(!t._h){var hr=document.createElement('tr'),a=document.createElement('th');a.textContent=i18nText('dashboard.top_processes.process','Process');
  var b=document.createElement('th');b.className='num';hr.appendChild(a);hr.appendChild(b);
  t.textContent='';t.appendChild(hr);t._h=true;}
 t.children[0].children[1].textContent=topMode==='ram'?'RAM':'% CPU';
 var empty=!top||!top.length,data=empty?[{name:topEmptyText()}]:top;
 t.children[0].style.display=empty?'none':'';
 for(var i=0;i<data.length;i++){var p=data[i],tr=t.children[i+1];
  if(!tr){tr=document.createElement('tr');tr.appendChild(document.createElement('td'));
   var c=document.createElement('td');c.className='num';tr.appendChild(c);t.appendChild(tr);}
  var nm=tr.children[0],cp=tr.children[1];
  if(nm.textContent!==p.name)nm.textContent=p.name;nm.title=empty?'':p.name;
  // The observer's own row (ha-paneld + its sampling probes) is excluded from the ranking and shown
  // dimmed at the bottom, so the list reads as the panel's real workload.
  var dim=empty||p.self;nm.style.color=dim?'var(--dim)':'';cp.style.color=p.self?'var(--dim)':'';
  tr.style.borderTop=p.self?'1px solid var(--self-row-border)':'';
  nm.style.fontStyle=p.self?'italic':'';cp.style.fontStyle=p.self?'italic':'';
  var cv=topMode==='ram'?(p.ramMb==null?'':p.ramMb+' MB'):(p.cpu==null?'':p.cpu+'%');if(cp.textContent!==cv)cp.textContent=cv;}
 while(t.children.length>data.length+1)t.removeChild(t.lastChild);
}
function setTopMode(mode){
 if(mode!=='cpu'&&mode!=='ram')return;topMode=mode;
 document.querySelectorAll('.top-process-mode').forEach(function(button){var on=button.dataset.mode===mode;button.setAttribute('aria-pressed',on?'true':'false');});
 paintTop(mode==='ram'?topRam:topCpu);hwm('topproc');
}
// Noisy state-stream contributors: one sortable-looking data shape instead of repeating the same
// "Noisy entity" key/value label for every contributor.
function paintNoisy(entities,identified){
 var t=document.getElementById('noisyentities');if(!t)return;
 var rows=entities||[],empty=!rows.length;
  if(!t._h){var hr=document.createElement('tr');
  [i18nText('dashboard.noisy.top_entities','Top entities'),i18nText('dashboard.noisy.rate','Rate'),i18nText('dashboard.noisy.payload','Payload')].forEach(function(label,index){var h=document.createElement('th');
   h.textContent=label;if(index)h.className=index===1?'num rate':'num payload';hr.appendChild(h);});
  t.textContent='';t.appendChild(hr);t._h=true;}
 t.children[0].style.display=empty?'none':'';
 var data=empty?[{entityId:identified?i18nText('dashboard.noisy.none','No noisy contributors in this sample'):i18nText('dashboard.noisy.aggregate_only','Busy entities are listed here only when the built-in renderer runs with Entity filtering on (Configure → Dashboard).')}]:rows;
 for(var i=0;i<data.length;i++){var e=data[i],tr=t.children[i+1];
  if(!tr){tr=document.createElement('tr');tr.appendChild(document.createElement('td'));
   var updates=document.createElement('td');updates.className='num rate';tr.appendChild(updates);
   var payload=document.createElement('td');payload.className='num payload';tr.appendChild(payload);t.appendChild(tr);}
  var id=tr.children[0],up=tr.children[1],pl=tr.children[2];
  if(id.textContent!==e.entityId)id.textContent=e.entityId;id.title=empty?'':e.entityId;
  var uv=empty?'':String(e.updates1h)+'/hr';if(up.textContent!==uv)up.textContent=uv;
  var pv=empty?'':fmtByteTotal(e.payloadBytes1h||0)+'/hr';if(pl.textContent!==pv)pl.textContent=pv;
  id.style.color=empty?'var(--dim)':'';up.style.color='';pl.style.color='';}
 while(t.children.length>data.length+1)t.removeChild(t.lastChild);
}
// Optional metric latch: once seen, the row stays (showing '–' when momentarily absent) for stable height.
var pseen={};
function opt(k,label,ok,val,suf){if(ok&&!pseen[k]){pseen[k]=true;settleCardSizeMemory();}if(!pseen[k])return null;
 return {label:label,val:ok?val:'–',suf:ok?(suf||''):'',col:ok?'':'var(--dim)'};}
function draw(){
 var c=document.getElementById('perfchart'),x=c.getContext('2d'),W=c.width,H=c.height;
 x.clearRect(0,0,W,H);
 x.lineWidth=1;x.font='11px system-ui,sans-serif';x.textBaseline='middle';
 [25,50,75].forEach(function(p){var y=H-p/100*H;
  x.strokeStyle=cssToken('chart-grid');x.beginPath();x.moveTo(0,y);x.lineTo(W,y);x.stroke();
  x.fillStyle=cssToken('chart-bg');x.fillRect(0,y-7,26,14);x.fillStyle=cssToken('chart-label');x.fillText(p+'%',2,y);});
 function line(a,col,dash){
  if(a.length<2)return;
  x.strokeStyle=col;x.lineWidth=2;x.setLineDash(dash);x.beginPath();
  var n=a.length,sx=W/(MAX-1);
  for(var i=0;i<n;i++){var px=W-(n-1-i)*sx,py=H-(a[i]/100)*H;i?x.lineTo(px,py):x.moveTo(px,py);}
  x.stroke();x.setLineDash([]);
 }
 // The dashes tell the lines apart without colour; the key under the chart shows the same ones.
 line(gpuH,cssToken('chart-gpu'),[3,4]);line(ramH,cssToken('chart-ram'),[10,5]);line(cpuH,cssToken('chart-cpu'),[]);
}
function drawResp(hist){
 var c=document.getElementById('respchart'),x=c.getContext('2d'),W=c.width,H=c.height;
 x.clearRect(0,0,W,H);
 x.font='10px system-ui,sans-serif';x.textBaseline='top';x.lineWidth=1;
 var lanes=[
  {name:i18nText('dashboard.responsiveness.interaction','interaction'),values:hist&&hist.interactionMs||[],max:1000,col:cssToken('chart-interaction'),unit:'ms'},
  {name:i18nText('dashboard.responsiveness.state_updates','state updates'),values:hist&&hist.updatesPerSec||[],max:Math.max(50,Math.max.apply(null,hist&&hist.updatesPerSec||[0])),col:cssToken('chart-updates'),unit:'/s'},
  {name:i18nText('dashboard.responsiveness.main_blocked','main blocked'),values:hist&&hist.blockedMsPerSec||[],max:1000,col:cssToken('chart-blocked'),unit:'ms/s'}];
 var lh=H/lanes.length;
 lanes.forEach(function(lane,index){
  var top=index*lh,bottom=top+lh-1;x.strokeStyle=cssToken('chart-grid');x.beginPath();x.moveTo(0,bottom);x.lineTo(W,bottom);x.stroke();
  x.fillStyle=cssToken('chart-bg');x.fillRect(0,top,116,14);x.fillStyle=cssToken('chart-label');
  x.fillText(lane.name+' · '+Math.round(lane.max)+' '+lane.unit,3,top+2);
  var a=lane.values,n=a.length;if(n<2)return;var sx=W/47;
  x.beginPath();for(var i=0;i<n;i++){var px=W-(n-1-i)*sx,py=bottom-Math.min(1,a[i]/lane.max)*(lh-17);
   i?x.lineTo(px,py):x.moveTo(px,py);}x.strokeStyle=lane.col;x.lineWidth=2;x.stroke();
 });
}
function fmtRate(n,unit){return n<10?n.toFixed(1)+' '+unit:Math.round(n)+' '+unit;}
function fmtBytes(n){if(n>=1048576)return (n/1048576).toFixed(1)+' MB/s';if(n>=1024)return (n/1024).toFixed(1)+' KB/s';return Math.round(n)+' B/s';}
function fmtByteTotal(n){if(n>=1048576)return (n/1048576).toFixed(1)+' MB';if(n>=1024)return (n/1024).toFixed(1)+' KB';return Math.round(n)+' B';}
function causeLabel(c){return ({ha_network_path:i18nText('dashboard.cause.ha_network_path','Network path to Home Assistant'),state_stream:i18nText('dashboard.cause.state_stream','State stream pressure'),dashboard_script:i18nText('dashboard.cause.dashboard_script','Dashboard/card JavaScript'),
 rendering_or_media:i18nText('dashboard.cause.rendering_or_media','Rendering, layout, or media'),system_contention:i18nText('dashboard.cause.system_contention','System process contention'),
 memory_or_renderer_instability:i18nText('dashboard.cause.memory_or_renderer_instability','Renderer or memory instability'),dashboard_or_state_proxy:i18nText('dashboard.cause.dashboard_or_state_proxy','Dashboard or state load (proxy)'),
 no_clear_dominant_cause:i18nText('dashboard.cause.no_clear_dominant_cause','No clear dominant cause')})[c]||i18nText('dashboard.cause.collecting','Collecting evidence');}
function rendererMeasurement(mode,r){
 var text=typeof i18nText==='function'?i18nText:function(key,fallback,vars){return fallback.replace(/\{([A-Za-z0-9_]+)\}/g,function(all,name){return vars&&vars[name]!=null?String(vars[name]):all;});};
 if(mode==='builtin_unavailable')return {header:text('dashboard.renderer.observer_unavailable_header','· no live measurements'),
  title:text('dashboard.renderer.observer_unavailable_title','This card has no measurements from the built-in dashboard'),
  rows:[{label:text('dashboard.renderer.measurement_mode','Measurement mode'),val:text('dashboard.renderer.observer_unavailable','no live measurements from the dashboard'),col:'var(--dim)'},
   {label:text('dashboard.renderer.restore','How to restore it'),val:text('dashboard.renderer.reload_to_retry','reload the built-in dashboard to retry'),
    suf:text('dashboard.renderer.update_webview','· if this persists, update the panel WebView')}]};
 if(r&&r.status!=='no-renderer'){
  var rows=[{label:text('dashboard.renderer.measurement_mode','Measurement mode'),val:text('dashboard.renderer.cpu_proxy','renderer CPU proxy'),suf:text('dashboard.renderer.not_tap_latency','· not actual tap latency'),col:'var(--dim)'},
   {label:text('dashboard.renderer.main_thread','Dashboard main-thread'),val:text('dashboard.renderer.core_percent','{percent}% of one core',{percent:r.mainPct}),suf:text('dashboard.renderer.saturated','· 100% means the renderer thread is saturated'),bold:true}];
  if(r.jankPct!=null)rows.push({label:text('dashboard.renderer.rendering_proxy','Rendering proxy'),val:text('dashboard.renderer.janky_percent','{percent}% janky',{percent:r.jankPct}),suf:r.p99!=null?text('dashboard.renderer.worst_frame','· worst frame {milliseconds} ms',{milliseconds:r.p99}):''});
  return {header:text('dashboard.renderer.external_proxy_header','· external renderer proxy'),title:text('dashboard.renderer.measuring','measuring {package}',{package:r.pkg}),rows:rows};
 }
 return {header:'',title:'',rows:[{label:text('dashboard.renderer.measurement_mode','Measurement mode'),val:r?text('dashboard.renderer.not_running','no running dashboard app seen yet'):text('dashboard.renderer.needs_root','no measurement yet; some panels cannot give one'),col:'var(--dim)'}]};
}
var PT=window.PaneldTransport;
function perf(d,known){   // the transport pauses the `perf` family while the tab is hidden
 try{
  if(known!=='known')throw new Error('perf unavailable');
  if(d.hist){cpuH=d.hist.cpu||[];ramH=d.hist.ram||[];gpuH=d.hist.gpu||[];}  // server FIFO
  draw();
  var ramOk=d.memTotalMb!=null&&d.memTotalMb>0&&d.memUsedMb!=null;
  var ramPct=ramOk?Math.round(d.memUsedMb*100/d.memTotalMb):null;
  var peak=(d.cores&&d.cores.length)?Math.max.apply(null,d.cores):d.cpu;
  var fok=!!(d.freqMhz&&d.freqMhz.length),cur=fok?Math.max.apply(null,d.freqMhz):0,mx=d.freqMaxMhz||0;
  var rows=[{label:'CPU',val:d.cpu==null?'–':d.cpu+'%',suf:peak==null?i18nText('dashboard.performance.waiting_sample','waiting for sample'):i18nText('dashboard.performance.peak_core','peak core {percent}%',{percent:peak})},
   opt('clk',i18nText('dashboard.performance.cpu_clock','CPU clock'),fok,(cur/1000).toFixed(2)+' GHz',mx?i18nText('dashboard.performance.clock_max','/ {gigahertz} GHz max',{gigahertz:(mx/1000).toFixed(2)}):''),
   opt('gpu','GPU',d.gpu!=null,d.gpu+'%',d.gpuMhz?d.gpuMhz+' MHz':''),
   {label:'RAM',val:ramOk?d.memUsedMb+' / '+d.memTotalMb+' MB ('+ramPct+'%)':'–'},
   opt('load',i18nText('dashboard.performance.load_average','Load avg'),!!(d.load&&d.load.length),d.load?d.load.join('  '):''),
   opt('temp',i18nText('dashboard.performance.temperature','Temperature'),d.tempC!=null,d.tempC!=null?d.tempC.toFixed(1)+' °C':''),
   opt('drawing',i18nText('dashboard.performance.drawing','Drawing the dashboard'),!!d.stack,d.stack?d.stack.total+'%':'',d.stack?i18nText('dashboard.performance.drawing_parts','· app {app}% · web page {page}% · video decoding {codec}% · screen {screen}%',d.stack):'')];
  (d.video||[]).forEach(function(v){rows.push({label:i18nText('dashboard.performance.video_stream','Dashboard video'),val:v.width+'×'+v.height+' · '+v.fps+' fps',suf:'· '+[v.codec,fmtBytes(v.kbps*125),v.card].filter(Boolean).join(' · ')});});
  paint('perf',rows.filter(Boolean));
  topCpu=d.top;topRam=d.topRam;perfSeen=true;perfRender=d.render!=null;paintTop(topMode==='ram'?topRam:topCpu);
  topProcessMemoryReady(topCpu);
  var r=d.render,smh=document.getElementById('smhdr'),dash=d.dashboard;
  perfMode=dash&&dash.mode||'';var direct=perfMode==='builtin_direct';
  // Built-in renderer self-measurement (time-to-interactive + involuntary-reload churn). It runs
  // in-process, so — unlike the root/daemon main-thread metric below — it shows even with no root.
  var bRows=[],b=d.builtin,costs=document.getElementById('cardcosts');if(costs)costs.hidden=!b;
  if(b){
   if(b.ttiColdMs>=0)bRows.push({label:i18nText('dashboard.responsiveness.time_to_interactive','Time to interactive'),val:i18nText('dashboard.responsiveness.cold_seconds','{seconds}s cold',{seconds:(b.ttiColdMs/1000).toFixed(1)}),suf:b.ttiWarmMedianMs>=0?i18nText('dashboard.responsiveness.reload_seconds','· reload {seconds}s',{seconds:(b.ttiWarmMedianMs/1000).toFixed(1)}):i18nText('dashboard.responsiveness.launch_ready','· launch → dashboard ready')});
   bRows.push({label:i18nText('dashboard.responsiveness.renderer_reloads','Renderer reloads (24h)'),val:''+b.reloads24h,col:b.reloads24h>0?'var(--fg-warn)':'var(--dim)',suf:b.reloads24h>0?i18nText('dashboard.responsiveness.heap_churn','· reloaded by itself'):i18nText('dashboard.common.stable','· stable')});
  }
  if(direct&&dash){
   smh.textContent=i18nText('dashboard.responsiveness.live_instrumentation','· built-in live instrumentation');var it=dash.interaction||{},bl=dash.blocking||{};
   var causeCol=dash.confidence==='high'?'var(--fg-bad)':(dash.confidence==='medium'?'var(--fg-warn)':'var(--dim)');
   var sm=[{label:i18nText('dashboard.responsiveness.likely_cause','Likely cause'),val:causeLabel(dash.likelyCause),suf:i18nText('dashboard.responsiveness.confidence','· {level} confidence',{level:dash.confidence}),col:causeCol,bold:true}];
   if(it.count)sm.push({label:i18nText('dashboard.responsiveness.tap_response','Tap response'),val:i18nText('dashboard.responsiveness.tap_percentiles','~p50 {p50} ms · ~p95 {p95} ms',{p50:it.p50Ms,p95:it.p95Ms}),
    suf:i18nText('dashboard.responsiveness.tap_breakdown','· worst {worst} ms = input {input} + handler {handler} + presentation {presentation}',{worst:it.worstMs,input:it.inputDelayMs,handler:it.processingMs,presentation:it.presentationMs})});
   else sm.push({label:i18nText('dashboard.responsiveness.tap_response','Tap response'),val:i18nText('dashboard.responsiveness.interact_to_measure','interact with the dashboard to measure'),col:'var(--dim)'});
   sm.push({label:i18nText('dashboard.responsiveness.main_thread_blocking','Main-thread blocking'),val:fmtRate(bl.blockedMsPerSec||0,'ms/s'),
    suf:i18nText('dashboard.responsiveness.blocking_detail','· p95 {p95} ms/s · longest frame {longest} ms',{p95:Math.round(bl.blockedP95MsPerSec||0),longest:Math.round(bl.longestFrameMs||0)})});
   paint('smtbl',sm.concat(bRows));drawResp(dash.history||{});
  }else{
   drawResp({});
   var measurement=rendererMeasurement(perfMode,r);
   smh.textContent=measurement.header;smh.title=measurement.title;
   paint('smtbl',measurement.rows.concat(bRows));
  }
  var stream=dash&&dash.stateStream||{},filter=dash&&dash.filter||{},sr=[];
  if(direct&&dash.sampleCount){
   sr.push({label:i18nText('dashboard.state_stream.state_updates','State updates'),val:fmtRate(stream.updatesPerSec||0,'/s'),suf:i18nText('dashboard.state_stream.p95_rate','· p95 {rate}',{rate:fmtRate(stream.updatesP95PerSec||0,'/s')})});
   sr.push({label:i18nText('dashboard.state_stream.state_payload','State payload'),val:fmtBytes(stream.payloadBytesPerSec||0),suf:i18nText('dashboard.state_stream.payload_detail','· p95 {rate} · uncompressed JSON',{rate:fmtBytes(stream.payloadP95BytesPerSec||0)})});
   sr.push({label:i18nText('dashboard.state_stream.main_thread','State-event main thread'),val:fmtRate(stream.mainThreadMsPerSec||0,'ms/s'),
    suf:i18nText('dashboard.state_stream.main_thread_detail','· p95 {p95} ms/s · longest {longest} ms',{p95:Math.round(stream.mainThreadP95MsPerSec||0),longest:Math.round(stream.longestStateTaskMs||0)})});
   sr.push({label:i18nText('dashboard.state_stream.initial_hydration','Initial hydration'),val:i18nText('dashboard.common.entity_count','{count} entities',{count:stream.hydrationUpdates||0})});
   sr.push({label:i18nText('dashboard.state_stream.subscription','Subscription'),val:filter.active?i18nText('dashboard.state_stream.filtered','filtered to {count} entities',{count:filter.entityCount}):i18nText('dashboard.state_stream.unfiltered','unfiltered'),
    col:filter.active?'var(--fg-ok)':'var(--fg-warn)'});
   paintNoisy(dash.topEntities||[],!!filter.active);
   if(stream.droppedFrames)sr.push({label:i18nText('dashboard.state_stream.measurement_drops','Measurement drops'),val:''+stream.droppedFrames,col:'var(--fg-warn)'});
  }else{
   sr.push({label:i18nText('dashboard.state_stream.state_stream','State stream'),val:direct?i18nText('dashboard.state_stream.waiting_ha','waiting for Home Assistant state traffic'):i18nText('dashboard.state_stream.available_builtin','available with the built-in renderer'),col:'var(--dim)'});
   paintNoisy([],false);
  }
  paint('streamtbl',sr);
  hwm('smtbl');hwm('streamtbl');hwm('topproc');
  document.getElementById('perfage').textContent=i18nText('dashboard.common.live','· live');
  cardSizeSourceReady('perf');
 }catch(e){document.getElementById('perfage').textContent=i18nText('dashboard.common.unavailable','· unavailable');}
}
PT.subscribe('perf',perf);
// The slowest cards on the shown view: a measurement that works the dashboard, so only the button starts one.
function cardCosts(button){
 var note=document.querySelector('#cardcosts .note'),table=document.getElementById('cardcosttbl');button.disabled=true;table.textContent='';
 note.textContent=i18nText('dashboard.card_costs.measuring','Measuring. This takes about ten seconds, and the dashboard may respond slowly meanwhile.');
 PT.request('dashboard.card_costs',{},{deadline_ms:60000}).then(function(reply){
  if(restOff(reply)){note.textContent=viewOnlyText();return;}
  if(reply.outcome!=='applied')throw new Error(reply.code||reply.outcome);
  reply.result.cards.forEach(function(card){var tr=table.insertRow(),name=tr.insertCell(),ms=tr.insertCell();
   name.textContent=[card.name,card.type].filter(Boolean).join(' · ');name.title=name.textContent;ms.className='num';ms.textContent=card.ms.toFixed(1)+' ms';});
  note.textContent=reply.result.cards.length?i18nText('dashboard.card_costs.result','The time to redraw each card once, slowest first. Camera video is not in these figures.'):i18nText('dashboard.card_costs.none','The dashboard view on the panel has no cards to measure.');
 }).catch(function(){note.textContent=i18nText('dashboard.card_costs.failed','The cards could not be measured. The dashboard must be showing on the panel with its screen on. Then try again.');})
 .then(function(){button.disabled=false;settleCardSizeMemory();});
}
// Live Sensors card — REUSABLE: sensorsCard(tableId, ageId) mounts the same card on any tab that
// includes a table + age element; rides the `sensors` family (2 s floor, paused while the tab is hidden).
function formatBrightness(raw){
 if(typeof raw!=='number'||!isFinite(raw)||raw<0)return null;
 var value=Math.max(0,Math.min(255,Math.round(raw)));
 return Math.round(value*100/255)+'% ('+value+')';
}
function proximityPhase(value){var normalized=String(value||'waiting').replace(/_/g,' ');return ({
 learning:i18nText('dashboard.sensors.phase_learning','learning'),calibrating:i18nText('dashboard.sensors.phase_calibrating','calibrating')
 })[normalized]||normalized;}
function proximityReading(p){
 var phase=proximityPhase(p.learning||p.phase||'waiting');
 if(p.health==='source_unavailable')return {val:i18nText('dashboard.common.unavailable','· unavailable'),suf:''};
 var state=p.near==null?phase:(p.near?i18nText('dashboard.sensors.near','near'):i18nText('dashboard.sensors.far','far'));
 var raw=typeof p.raw==='number'&&isFinite(p.raw)?i18nText('dashboard.sensors.raw','raw {value}',{value:p.raw}):'';
 var level=p.level;
 var calibrated=p.presenceReady===true&&!p.sessionActive&&typeof level==='number'&&isFinite(level);
 if(p.mode==='ranged')return {val:calibrated?Math.round(Math.max(0,Math.min(100,level)))+'%':(raw||state),suf:(calibrated&&raw?raw+' · ':'')+state};
 return {val:state,suf:raw};
}
function sensorsCard(tbl,age){
 function fA(a){return a==null?'':(a<90?i18nText('dashboard.sensors.seconds_ago','· {count}s ago',{count:a}):(a<5400?i18nText('dashboard.sensors.minutes_ago','· {count}m ago',{count:Math.round(a/60)}):i18nText('dashboard.sensors.hours_ago','· {count}h ago',{count:Math.round(a/3600)})));}
 function s(d,known){
  try{
   if(known!=='known')throw new Error('sensors unavailable');
   var rows=[];
   if(d.light&&d.light.present)rows.push({label:i18nText('dashboard.sensors.ambient_light','Ambient light'),val:d.light.lux!=null?d.light.lux+' lx':i18nText('dashboard.sensors.no_reading','no reading yet'),suf:fA(d.light.age_s)});
   if(d.colour_temperature&&d.colour_temperature.present){var c=d.colour_temperature;
    rows.push({label:i18nText('dashboard.sensors.estimated_colour_temperature','Estimated colour temperature'),val:typeof c.kelvin==='number'&&isFinite(c.kelvin)&&c.kelvin>0?c.kelvin+' K':i18nText('dashboard.sensors.no_reading','no reading yet'),suf:fA(c.age_s)});}
   if(d.proximity&&d.proximity.present){var p=d.proximity,reading=proximityReading(p);
    rows.push({label:i18nText('dashboard.sensors.proximity','Proximity'),val:reading.val,suf:[reading.suf,fA(p.age_s)].filter(Boolean).join(' ')});}
   if(d.temperature&&d.temperature.present)rows.push({label:i18nText('dashboard.performance.temperature','Temperature'),val:d.temperature.c!=null?d.temperature.c+' °C':i18nText('dashboard.sensors.no_reading','no reading yet'),suf:fA(d.temperature.age_s)});
   if(d.humidity&&d.humidity.present)rows.push({label:i18nText('dashboard.sensors.humidity','Humidity'),val:d.humidity.pct!=null?d.humidity.pct+' %':i18nText('dashboard.sensors.no_reading','no reading yet'),suf:fA(d.humidity.age_s)});
   if(d.volume_pct!=null&&d.volume_pct>=0)rows.push({label:i18nText('dashboard.sensors.volume','Volume'),val:d.volume_pct+' %'});
   var brightness=formatBrightness(d.brightness);
   if(brightness!=null)rows.push({label:i18nText('dashboard.sensors.brightness','Brightness'),val:brightness});
   if(!rows.length)rows.push({label:'',val:i18nText('dashboard.sensors.none','no sensors on this panel'),col:'var(--dim)'});
   paint(tbl,rows);
   var a=document.getElementById(age);if(a)a.textContent=i18nText('dashboard.common.live','· live');
   cardSizeSourceReady('sensors');
  }catch(e){var a=document.getElementById(age);if(a)a.textContent=i18nText('dashboard.common.unavailable','· unavailable');}
 }
 PT.subscribe('sensors',s);
}
sensorsCard('senstbl','sensage');
// Live Camera stream card — what the encode session was ASKED for, beside what it is DELIVERING.
// Mounted only where the server rendered the card (a board whose profile declares a camera), and fed
// by the `camera` family (the camera/status body), which is byte-for-byte the object the `status` read carries under `camera`.
//
// Two things this card deliberately does NOT do. It never quotes a CPU figure: a hardware encode runs
// in the codec HAL and through the compositor as much as in this app, so no single process is "what the
// camera costs" and naming one would be a comfortable lie — the panel's whole load is on the
// Performance and Top processes cards instead. And it never turns a shortfall into a ceiling: nothing
// here clamps, rewrites or hides what was requested. The request stands, the panel reports what it
// managed, and the person reading it makes the trade — which is the entire reason for showing it.
// A delivered rate below this share of the requested one is reported as a shortfall. It is a display
// tolerance, not a cap: a couple of frames' slack is ordinary pacing jitter and not worth an alarm.
var CAMERA_SHORTFALL_RATIO=0.85;
// Consecutive readings that agree before the verdict flips — in either direction, so a recovery is
// trusted no faster than a fault was.
var CAMERA_VERDICT_POLLS=3;
// ...and the run must also SPAN this long, which is the window the panel measures delivery over.
// Three polls two seconds apart cover about four seconds, so a count on its own can promote a verdict
// from readings drawn from overlapping data. The elapsed test is what makes "sustained" mean sustained.
var CAMERA_WINDOW_MS=5000;
// Consecutive also means consecutive in time. Two readings further apart than this — a tab that was
// hidden, a poll that never answered, a response that crawled back — are not a run whatever the
// counter says. A gap is absence of evidence, and absence of evidence is never evidence.
var CAMERA_MAX_GAP_MS=6000;
function cameraCard(tbl,hdr){
 if(!document.getElementById(tbl))return;
 // Three verdicts, not two: until a run qualifies, the honest answer is that the card does not yet
 // know, and saying "delivering what it was asked for" beside a rate that is plainly short would be
 // the card contradicting itself while it makes up its mind.
 var verdict='measuring',runShort=null,runCount=0,runStartedAt=0,lastReadingAt=0;
 // One read of this card in flight at a time. That, on its own, is what makes an out-of-order apply
 // impossible: a slow answer cannot land after a fast one when the fast one was never started. A
 // sequence number beside it would be unreachable code, so there isn't one — the guarantee is the
 // guard, and the tests assert it as a number by counting overlapping requests at the server.
 function n(v){return typeof v==='number'&&isFinite(v)?v:null;}
 function one(v){return Math.round(v*10)/10;}
 function head(text){var h=document.getElementById(hdr);if(h)h.textContent=text;}
 // Absence must never leave a verdict standing, and it must never age into one either.
 function forget(){verdict='measuring';runShort=null;runCount=0;runStartedAt=0;}
 // A run is a set of readings that agree with each other, follow each other without a gap, and
 // together span more than one measurement window. Any of those three failing starts it again.
 function observe(short,now){
  if(runShort!==short||!runCount){runShort=short;runCount=0;runStartedAt=now;}
  runCount++;
  if(runCount>=CAMERA_VERDICT_POLLS&&now-runStartedAt>=CAMERA_WINDOW_MS)verdict=short?'short':'ok';
 }
 function watchers(d){
  var c=n(d.clients)||0,s=n(d.stream_clients)||0;
  if(!c)return i18nText('dashboard.camera.watchers.none','nobody is watching');
  var watching=window.HaI18n.plural('dashboard.camera.watchers',c,'{count} client','{count} clients',{count:c});
  return s?i18nText('dashboard.camera.watchers.streaming','{watching}, {count} streaming',{watching:watching,count:s}):watching;
 }
 function session(d){
  switch(d.state){
   case 'live':return i18nText('dashboard.camera.session.open','open');
   case 'opening':return i18nText('dashboard.camera.session.opening','opening');
   case 'idle':return i18nText('dashboard.camera.session.closed','closed');
   case 'disabled':return i18nText('dashboard.camera.session.off','off');
   case 'permission_needed':return i18nText('dashboard.camera.session.permission_needed','waiting for the Android camera permission');
   case 'degraded':return i18nText('dashboard.camera.session.degraded','stopped retrying after {count} failures',{count:n(d.consecutive_failures)||0});
   case 'stopping':return i18nText('dashboard.camera.session.stopping','stopping');
   case 'absent':return i18nText('dashboard.camera.session.absent','no camera on this panel');
   default:return i18nText('dashboard.camera.session.unavailable','unavailable');
  }
 }
 function actionText(action){
  switch(action){
   case 'turn on the camera setting to serve a stream':return i18nText('dashboard.camera.action.enable','Turn Camera on in Configure → Camera to stream from this panel.');
   case 'turn the camera setting off and on again, then grant the permission when Android asks':return i18nText('dashboard.camera.action.reenable_permission','Panel Assistant is not allowed to use the camera. Turn Camera off and on again in Configure → Camera, then allow it when Android asks on the panel. If Android does not ask, allow the camera for Panel Assistant in the panel\'s Android settings.');
   case 'grant the camera permission on the panel when prompted':return i18nText('dashboard.camera.action.grant_permission','Android has not yet allowed Panel Assistant to use the camera. Wake the panel, open Panel Assistant on its screen, and allow the camera when Android asks.');
   case 'check the camera hardware; a new client after the hold retries':return i18nText('dashboard.camera.action.check_hardware','The camera kept failing, so the panel closed it. Open the stream again after 30 seconds. If it still fails, download the Diagnostics dump from this page and open an issue.');
   case 'the profile declares a camera this board does not expose; correct hardware.camera in the profile':return i18nText('dashboard.camera.action.misdeclared_profile','This panel\'s device profile lists a camera, but Android finds none, so there is nothing to stream. Turn Camera off in Configure → Camera.');
   case 'wake the panel: a camera session can only start while the dashboard is visible':return i18nText('dashboard.camera.action.wake_panel','The camera could not open. Android may block it while Panel Assistant is not on the panel\'s screen. Wake the panel, open Panel Assistant there, then open the stream again after 30 seconds.');
   case 'the camera-in-use light could not be shown; check overlay permission and the LED':return i18nText('dashboard.camera.action.check_indicator','The camera is closed because the panel could not show its red camera light. Wake the panel, wait 30 seconds, then open the stream again. If the screen was already on, allow Panel Assistant to display over other apps in the panel\'s Android settings.');
   case 'another app is using the camera; close it, then retry after the hold':return i18nText('dashboard.camera.action.in_use','Another app was using this panel\'s camera. Close that app, wait 30 seconds, then open the stream again.');
   case 'a dashboard page is using the camera; retry when it stops':return i18nText('dashboard.camera.action.page','A page on this panel\'s dashboard is using the camera, for example for a video call. Open the stream again when it has finished.');
   case 'this panel has no hardware H.264 encoder, so its camera cannot stream':return i18nText('dashboard.camera.action.encoder_missing','Android lists no hardware video encoder that this panel can use, so its camera cannot stream. No setting changes this. Turn Camera off in Configure → Camera.');
   case "the hardware H.264 encoder does not support the stream's picture size; choose another resolution":return i18nText('dashboard.camera.action.encoder_size','This panel\'s video encoder does not support the stream\'s picture size. Choose a different Resolution in Configure → Camera, or change it in the stream\'s address if it is set there. Then wait 30 seconds and open the stream again.');
   case 'the H.264 encoder failed or did not start; a new client after the hold retries':return i18nText('dashboard.camera.action.encoder_unavailable','The panel\'s video encoder failed or did not start, so the stream stopped. Open the stream again after 30 seconds. If it still fails, download the Diagnostics dump from this page and open an issue.');
   default:return action;
  }
 }
 function faultText(fault){
  switch(fault){
   case 'device_error':return i18nText('dashboard.camera.fault.device_error','camera device error');
   case 'disconnected':return i18nText('dashboard.camera.fault.disconnected','camera disconnected');
   default:return fault.replace(/_/g,' ');
  }
 }
 function render(d,now){
  var rows=[{label:i18nText('dashboard.camera.label.session','Session'),val:session(d),suf:'· '+watchers(d)}];
  var act=(typeof d.action==='string'&&d.action&&d.action!=='none')?actionText(d.action):null;
  var enc=(typeof d.encoder==='string'&&d.encoder)?d.encoder:null;
  var streams=n(d.stream_clients)||0;
  var w=n(d.encode_width),h=n(d.encode_height),bound=n(d.encode_fps),cap=n(d.encode_kbps);
  // What the stream client asked the URL for.
  var asked=n(d.requested_fps);
  var got=n(d.delivered_fps),gotKbps=n(d.delivered_kbps);
  if(!enc){
   // Nothing is encoding, and WHY differs. A failed open or encoder drops its viewers, so the session is
   // already idle: say what failed rather than that an idle camera costs nothing.
   if(d.state==='idle'&&!act)rows.push({label:i18nText('dashboard.camera.label.encoding','Encoding'),val:i18nText('dashboard.camera.encoding.nothing','nothing is being encoded'),col:'var(--dim)',suf:i18nText('dashboard.camera.encoding.idle_cost','· an idle camera costs the panel nothing')});
   else if(streams>0)rows.push({label:i18nText('dashboard.camera.label.encoding','Encoding'),val:i18nText('dashboard.camera.encoding.waiting','waiting for the encoder'),col:'var(--dim)',suf:i18nText('dashboard.camera.encoding.waiting_with_rate','· a stream asked for {rate} fps and the encoder has not started yet',{rate:asked})});
   else rows.push({label:i18nText('dashboard.camera.label.encoding','Encoding'),val:i18nText('dashboard.camera.encoding.no_stream','no stream is encoding'),col:'var(--dim)',suf:act?'· '+act:''});
   forget();
   head('· '+session(d));
   return rows;
  }
  rows.push({label:i18nText('dashboard.camera.label.encoder','Encoder'),val:enc,suf:(w&&h)?'· '+w+'×'+h:''});
  // The verdict is measured against the rate the stream ASKED for, when the panel knows it.
  var want=asked!=null?asked:bound;
  var age=n(d.last_frame_age_ms);
  var fault=(typeof d.fault==='string'&&d.fault&&d.fault!=='none')?faultText(d.fault):null;
  // An encoder bound to a session that has stopped receiving frames reports no delivered rate at all,
  // exactly as one that has not started yet does. Reading both as "starting…" would leave a stalled
  // stream looking like a warming-up one for as long as it stayed broken.
  var stalled=got!=null?null:(fault?i18nText('dashboard.camera.frame_rate.stopped','stopped — {fault}',{fault:fault}):((age!=null&&age>CAMERA_WINDOW_MS)?i18nText('dashboard.camera.frame_rate.no_frames','no frames for {seconds}s',{seconds:Math.round(age/1000)}):null));
  if(stalled){
   rows.push({label:i18nText('dashboard.camera.label.frame_rate','Frame rate'),val:stalled,col:'var(--fg-warn)',bold:true,suf:want?i18nText('dashboard.camera.frame_rate.asked','· asked for {rate} fps',{rate:want}):''});
   forget();
   head('· '+stalled);
  }else if(got==null){
   rows.push({label:i18nText('dashboard.camera.label.frame_rate','Frame rate'),val:i18nText('dashboard.camera.status.starting','starting…'),col:'var(--dim)',suf:want?i18nText('dashboard.camera.frame_rate.asked','· asked for {rate} fps',{rate:want}):''});
   forget();
   head('· '+i18nText('dashboard.camera.status.starting_plain','starting'));
  }else{
   observe(got<want*CAMERA_SHORTFALL_RATIO,now);
   rows.push({label:i18nText('dashboard.camera.label.frame_rate','Frame rate'),val:i18nText('dashboard.camera.frame_rate.of_requested','{delivered} of {requested} fps',{delivered:one(got),requested:want}),bold:verdict==='short',col:verdict==='short'?'var(--fg-warn)':'',
    suf:i18nText('dashboard.camera.frame_rate.comparison','· delivered against what was asked for')});
   head('· '+i18nText('dashboard.camera.frame_rate.of_requested','{delivered} of {requested} fps',{delivered:one(got),requested:want}));
  }
  // Bitrate is a cap, never a target: a still scene needs fewer bits and using fewer is the encoder
  // working, not failing. It is shown for the trade — resolution and rate are what spend it — and it
  // is deliberately kept out of the shortfall verdict, which is about frame rate alone.
  if(stalled)rows.push({label:i18nText('dashboard.camera.label.bitrate','Bitrate'),val:i18nText('dashboard.camera.bitrate.nothing','nothing delivered'),col:'var(--dim)',suf:cap?i18nText('dashboard.camera.bitrate.cap','· cap {cap} kbps',{cap:cap}):''});
  else if(gotKbps==null)rows.push({label:i18nText('dashboard.camera.label.bitrate','Bitrate'),val:i18nText('dashboard.camera.status.starting','starting…'),col:'var(--dim)',suf:cap?i18nText('dashboard.camera.bitrate.cap','· cap {cap} kbps',{cap:cap}):''});
  // Measured on a WF1589T at 1080p: 4846 kbps against a 2000 kbps cap. The encoder can overshoot the
  // bitrate it was given, so the row cannot assume the delivered figure sits under the cap and call
  // every reading normal — that would print reassurance over the one number that had gone wrong.
  else if(gotKbps>cap)rows.push({label:i18nText('dashboard.camera.label.bitrate','Bitrate'),val:i18nText('dashboard.camera.bitrate.of_cap','{delivered} of {cap} kbps cap',{delivered:gotKbps,cap:cap}),col:'var(--fg-warn)',bold:true,
   suf:i18nText('dashboard.camera.bitrate.over_cap','· over the cap it was given; the encoder is spending more of the network than it was allowed')});
  else rows.push({label:i18nText('dashboard.camera.label.bitrate','Bitrate'),val:i18nText('dashboard.camera.bitrate.of_cap','{delivered} of {cap} kbps cap',{delivered:gotKbps,cap:cap}),suf:i18nText('dashboard.camera.bitrate.under_cap','· under the cap is normal for a still scene')});
  // The verdict states what was observed and what can be done about it. It does not name a cause:
  // capture pacing, the encode path and contention with whatever else holds the video hardware are
  // all candidates, none of them is established here, and guessing in this row would send the person
  // reading it to fix the wrong thing.
  rows.push(stalled
   ?{label:i18nText('dashboard.camera.label.delivery','Delivery'),val:i18nText('dashboard.camera.delivery.not_delivering','not delivering'),col:'var(--fg-warn)',bold:true,
     suf:act?'· '+act:i18nText('dashboard.camera.delivery.no_frames','· the encoder is bound to the session but no frames are arriving')}
   :verdict==='short'
   ?{label:i18nText('dashboard.camera.label.delivery','Delivery'),val:i18nText('dashboard.camera.delivery.short','not keeping up'),col:'var(--fg-warn)',bold:true,
     suf:i18nText('dashboard.camera.delivery.short_help','· lower the frame rate or the resolution on Configure → Camera, or accept the rate this panel is giving; why it is short is not established here')}
   :verdict==='ok'
    ?{label:i18nText('dashboard.camera.label.delivery','Delivery'),val:i18nText('dashboard.camera.delivery.ok','delivering what it was asked for'),col:'var(--fg-ok)'}
    :{label:i18nText('dashboard.camera.label.delivery','Delivery'),val:i18nText('dashboard.camera.delivery.measuring','measuring…'),col:'var(--dim)',suf:i18nText('dashboard.camera.delivery.measuring_help','· waiting for enough consecutive readings to judge')});
  return rows;
 }
 function poll(d,known){
  // A hidden tab ends the subscription; the gap it leaves behind is not evidence, so the run it was
  // building is dropped (CAMERA_MAX_GAP_MS) rather than resumed on the far side of it.
  try{
   if(known!=='known')throw new Error('camera unavailable');
   var now=Date.now();
   if(lastReadingAt&&now-lastReadingAt>CAMERA_MAX_GAP_MS)forget();
   lastReadingAt=now;
   paint(tbl,render(d,now));hwm(tbl);
  }catch(e){
   // No usable status arrived, so every figure on this card is now of unknown age. Showing the last
   // ones under a live heading would be the reassuring-but-wrong answer; drop them and say so.
   forget();lastReadingAt=0;
   paint(tbl,[{label:i18nText('dashboard.camera.label.camera','Camera'),val:i18nText('dashboard.camera.error.status_unavailable','status unavailable'),col:'var(--dim)',suf:i18nText('dashboard.camera.error.no_answer','· this page could not get the camera\'s status. Reload this page. If that does not help, check that the panel is on and connected to your network.')}]);hwm(tbl);
   head('· '+i18nText('dashboard.camera.session.unavailable','unavailable'));
  }finally{
   cardSizeSourceReady('camera');
  }
 }
 PT.subscribe('camera',poll);
}
cameraCard('camtbl','camhdr');
// High-water-mark: the two live cards whose heights swing most — Responsiveness (the Rendering-load row
// flips between a long "X% janky…" line and a short "idle") and Top processes (process names wrap to 1–2
// lines) — never shrink below the tallest they've been (latched min-height on the card). They stop jumping
// between 2s polls; grow occasionally, then settle. Reset on resize (column width changes re-wrap content,
// voiding the old max). Other cards keep wrapping freely — only these two opted in.
function hwm(id){var t=document.getElementById(id);if(!t)return;var c=t.parentNode,hint=c.getAttribute('data-card-size-hint');
 if(hint&&c.style.minHeight===hint+'px')c.style.minHeight='';
 var h=c.offsetHeight;if(h>(c._hwm||0))c._hwm=h;
 c.style.minHeight=hint?hint+'px':(c._hwm?c._hwm+'px':'');}
window.addEventListener('resize',function(){['smtbl','streamtbl','topproc','camtbl'].forEach(function(id){var t=document.getElementById(id),c=t&&t.parentNode;if(c){c._hwm=0;c.style.minHeight='';}});});

// Controls panel: at compact desktop widths collapse the labelled action row to icons-only when it would
// wrap. A narrow panel (600px or below) uses the CSS two-column, 48px labelled grid instead so Dashboard remains
// recognisable. Runs on load, resize, and after controls re-render (hydrate + the 2s status refresh).
// A control whose own label runs onto a second line (a longer translation in the two-column phone grid).
function labelWraps(node){var range=document.createRange();range.selectNodeContents(node);var tops=[];
 Array.prototype.forEach.call(range.getClientRects(),function(r){if(r.width>0.5&&!tops.some(function(t){return Math.abs(t-r.top)<r.height/2;}))tops.push(r.top);});
 return tops.length>1;}
function fitControls(){
 var row=document.querySelector('#ctlzone .ctlrow');
 if(!row)return;
 var tiles=document.querySelectorAll('#ctlzone .ctlrow .pbtn');
 Array.prototype.forEach.call(tiles,function(b){b.classList.remove('ctl-wide');});
 if(window.matchMedia&&window.matchMedia('(max-width:600px)').matches){row.classList.remove('collapsed');
  // Phone grid: a tile whose label would wrap takes the full row instead, so it stays on one line.
  Array.prototype.filter.call(tiles,labelWraps).forEach(function(b){b.classList.add('ctl-wide');});
  return;}
 row.classList.remove('collapsed');                 // show labels, let it wrap naturally
 var btn=row.querySelector('.pbtn');
 var oneLine=btn?btn.offsetHeight:32;
 var wrapped=row.offsetHeight>oneLine+4;             // taller than one button => it wrapped to 2+ lines
 row.classList.toggle('collapsed',wrapped);
}
window.addEventListener('resize',fitControls);
if(document.readyState!=='loading')fitControls();else document.addEventListener('DOMContentLoaded',fitControls);
// Transport reply headers (lower-case names) behind the Headers.get() shape the screenshot code reads.
function replyHeaders(reply){var h=reply.headers||{};return {get:function(name){var v=h[String(name).toLowerCase()];return v==null?null:v;}};}
function viewOnlyText(){return i18nText('dashboard.common.view_only','This page can only view the panel, so that was not carried out. Open the panel from Panel Assistant in Home Assistant and try again there.');}
function restOff(reply){return !!(reply.result&&reply.result.error==='rest_api_off');}
// The sidebar answers a request it lost with a bare failure, so the panel may still have acted on it.
function unanswered(reply){return !reply.status&&reply.outcome==='failed'&&reply.code==='failed';}
function inspApply(d,stopping){
 var hdr=document.getElementById('insthdr'),hint=document.getElementById('insthint');
 hdr.textContent=d.running?i18nText('dashboard.inspect.on','· on'):i18nText('dashboard.inspect.off','· off');
 if(d.status==='no-socket')hint.textContent=perfMode.indexOf('builtin')===0?i18nText('dashboard.inspect.enable_builtin','The panel found no dashboard open to remote debugging, so nothing was started. The built-in renderer allows it only while Network ADB is on (Configure → System), and a change there takes effect after the panel restarts. Network ADB is a security risk, so turn it on only while you need it.'):i18nText('dashboard.inspect.enable_in_companion','The panel found no dashboard app open to remote debugging, so nothing was started. In Home Assistant Companion, turn on Settings → Troubleshooting → "WebView remote debugging". Then restart the dashboard app and press Enable again.');
 else if(d.status==='needs-root')hint.textContent=i18nText('dashboard.inspect.needs_root','Remote debugging is not available, because it needs system access that Panel Assistant does not have on this panel. Nothing was changed, and the dashboard is not affected.');
 else if(d.status==='failed'&&d.running)hint.textContent=i18nText('dashboard.inspect.stop_failed','Remote debugging may still be open to your network, because the panel could not confirm that it is closed. Press Stop. If this message returns, restart the panel.');
 else if((d.status==='failed'||d.status==='no-binary')&&!stopping)hint.textContent=i18nText('dashboard.inspect.start_failed','Remote debugging could not be started. The dashboard is not affected. Press Enable to try again.');
 else if(d.running)hint.textContent=i18nText('dashboard.inspect.running','Relay on. In chrome://inspect the dashboard now appears under Remote Target — click inspect. If it does not show, the host must be added before enabling — add {host} in Configure…, then refresh chrome://inspect. Exposes DevTools to the LAN while on; press Stop when done.',{host:location.hostname+':'+d.port});
 else hint.textContent=(perfMode==='builtin_direct'?i18nText('dashboard.inspect.direct_instrumentation','The performance cards above use direct built-in instrumentation without DevTools.')+' ':'')+i18nText('dashboard.inspect.instructions','For deeper inspection, open chrome://inspect → Configure…, add {host}, then press Enable. Companion also requires Settings → Troubleshooting → WebView remote debugging and a dashboard relaunch. The relay needs root.',{host:location.hostname+':'+d.port});
 cardSizeSourceReady('inspect');
}
async function insp(){try{var d=(await PT.request('inspect')).result;inspApply(d);}catch(e){}}
// The hint is a live region only once its buttons are used: every page load fills it with a long instruction.
function inspStart(){var hint=document.getElementById('insthint');if(hint)hint.setAttribute('role','status');
 PT.request('inspect.start').then(function(reply){
  if(unanswered(reply))throw new Error('no answer');
  if(reply.outcome==='applied')inspApply(reply.result);
  else if(hint)hint.textContent=restOff(reply)?viewOnlyText():i18nText('dashboard.inspect.start_failed','Remote debugging could not be started. The dashboard is not affected. Press Enable to try again.');
 }).catch(function(){if(hint)hint.textContent=i18nText('dashboard.inspect.start_unconfirmed','The panel did not answer, so remote debugging may or may not be on. Reload this page to check.');});}
function inspStop(){var hint=document.getElementById('insthint');if(hint)hint.setAttribute('role','status');
 PT.request('inspect.stop').then(function(reply){
  if(restOff(reply)){if(hint)hint.textContent=viewOnlyText();return;}
  if(reply.outcome!=='applied'||!reply.result)throw new Error('stop not confirmed');
  inspApply(reply.result,true);
 }).catch(function(){if(hint)hint.textContent=i18nText('dashboard.inspect.stop_failed','Remote debugging may still be open to your network, because the panel could not confirm that it is closed. Press Stop. If this message returns, restart the panel.');});}

// Ask the developer (Capabilities card), the same page as in Home Assistant Repairs. Automatic has the panel upload its
// report (support_report) and shows the reference; Manual shows the diagnostics dump to copy. Nothing is sent or
// read before Submit. `supportRun` is the open dialog; an answer for a closed one is dropped.
var supportRun=null;
function supportEl(id){return document.getElementById('support-'+id);}
function supportText(id,text){var el=supportEl(id);if(el.textContent!==text)el.textContent=text;}
function supportStep(step){
 supportEl('choose').hidden=supportEl('submit').hidden=step!=='choose';
 supportEl('copy').hidden=supportEl('copy-report').hidden=step!=='copy';
 supportEl('sent').hidden=supportEl('copy-reference').hidden=step!=='sent';
 supportText('title',step==='copy'?i18nText('dashboard.support_report.copy_title','Copy the report'):step==='sent'?i18nText('dashboard.support_report.sent_title','Report sent'):i18nText('dashboard.support_report.open','Ask the developer'));
 supportText('close',step==='choose'?i18nText('dashboard.support_report.cancel','Cancel'):i18nText('dashboard.support_report.close','Close'));}
function supportBusy(busy,text){supportRun.busy=busy;supportEl('how').disabled=supportEl('submit').disabled=supportEl('close').disabled=busy;supportText('status',text||'');}
function supportError(text){supportText('error',text);supportEl('error').hidden=!text;}
function supportOpen(){var dialog=supportEl('dialog');if(dialog.open)return;
 supportRun={busy:false};supportEl('automatic').checked=true;supportStep('choose');supportBusy(false);supportError('');
 dialog.oncancel=function(event){if(supportRun&&supportRun.busy)event.preventDefault();};
 dialog.onclose=function(){supportRun=null;supportEl('text').value='';supportEl('open').focus();};
 dialog.showModal();}
function supportClose(){if(!supportRun||!supportRun.busy)supportEl('dialog').close();}
function supportSubmit(){var run=supportRun;if(!run||run.busy)return;
 var manual=supportEl('manual').checked;supportError('');
 supportBusy(true,manual?'':i18nText('dashboard.support_report.sending','Sending…'));
 (manual?supportRead():supportSend()).then(function(show){if(run!==supportRun)return;supportBusy(false);show();},
 function(){if(run!==supportRun)return;supportBusy(false);
  supportError(manual?i18nText('dashboard.support_report.load_failed','The report could not be read from the panel. Select Submit to try again.'):i18nText('dashboard.support_report.failed','The report could not be sent. Select Submit to try again, or choose Manual to copy the report yourself.'));
  supportEl('submit').focus();});}
function supportRead(){return PT.request('diag').then(function(reply){
 if(!reply||reply.outcome!=='applied'||typeof reply.result!=='string'||!reply.result)throw new Error('no_report');
 return function(){supportEl('text').value=reply.result;supportStep('copy');supportEl('copy-report').focus();};});}
function supportSend(){return PT.request('support_report').then(function(reply){var id=reply&&reply.result&&reply.result.id;
 if(!reply||reply.outcome!=='applied'||typeof id!=='string'||!/^PA-[1-9][0-9]{5}$/.test(id))throw new Error('send_failed');
 return function(){supportRun.reference=id;
  supportText('receipt',i18nText('dashboard.support_report.receipt','The report was sent. Your reference is {reference}.',{reference:id}));
  supportText('quote',i18nText('dashboard.support_report.quote','Add what you were doing to the issue. Only the developer can read the report, so quote {reference} in any GitHub discussion or Discord message about this problem too.',{reference:id}));
  supportEl('issue').href='https://github.com/panel-assistant/ha-integration/issues/new?title='+encodeURIComponent('Panel problem (support report '+id+')')+'&body='+encodeURIComponent('Support report reference: '+id+'\n\nWhat were you doing?\n\n\nWhat happened on the panel?\n');
  supportStep('sent');supportEl('title').focus();};});}
// A panel page is plain HTTP and the sidebar's frame has no clipboard permission, so copy the selected text itself.
function supportCopied(){var copied=false;try{copied=document.execCommand('copy');}catch(e){}
 supportText('status',copied?i18nText('dashboard.support_report.copied','Copied to the clipboard.'):i18nText('dashboard.support_report.selected','The text is selected. Use your device’s copy command.'));}
function supportCopyReport(){var text=supportEl('text');text.focus();text.select();supportCopied();}
function supportCopyReference(){var sentence=supportEl('receipt').firstChild,id=supportRun.reference,at=sentence.data.indexOf(id);
 window.getSelection().setBaseAndExtent(sentence,at,sentence,at+id.length);supportCopied();}
insp();

var scheduleDashboardColumnAlignment=window.CardColumnAlignment
 ?window.CardColumnAlignment.attach('dashboard-cards')
 :function(){};
scheduleDashboardColumnAlignment();

// Build watch moved to the shared /assets/buildwatch.js (loaded by EVERY page, not just the dashboard).

// Controls card actions: POST /action a=<back|recents|launcher|admin_launcher|dashboard|reload|reboot>.
// Dashboard only foregrounds the effective renderer; Reload is the separate recovery action. Reboot confirms first.
function controlMessage(text){var zone=document.getElementById('ctlzone');if(!zone)return;
 var note=document.getElementById('ctlmsg');if(!note){note=document.createElement('p');note.id='ctlmsg';note.className='note';note.setAttribute('role','status');note.setAttribute('aria-live','polite');zone.appendChild(note);}note.textContent=text||'';}
function actionUnconfirmed(a){controlMessage(a==='reboot'?i18nText('dashboard.actions.reboot_no_answer','The panel is not answering, which is normal while it reboots. Reload this page in a few minutes. If it does not open, check the panel.'):i18nText('dashboard.actions.failed_network','The panel did not confirm that action, so it may or may not have run. Check the panel before you try again.'));}
function act(a){if(a==='reboot'&&!confirm(i18nText('dashboard.actions.confirm_reboot','Reboot this panel now?')))return;
 (a==='reload'||a==='reboot'?PT.command(a):a==='dashboard'?PT.request('action.dashboard'):PT.request('action',{a:a}))
 .then(function(reply){
  if(reply.outcome==='applied')controlMessage('');
  else if(restOff(reply))controlMessage(viewOnlyText());
  else if(a==='reboot'&&((reply.result&&reply.result.error==='device-credential')||(!reply.status&&reply.code==='not_commandable')))controlMessage(i18nText('dashboard.actions.reboot_screen_lock','The panel was not rebooted, because it has a screen lock and someone would have to unlock it afterwards. Restart it at the panel when you are there to unlock it.'));
  else if(unanswered(reply))actionUnconfirmed(a);
  else controlMessage(i18nText('dashboard.actions.failed_http','The panel could not complete that action. Wait a few seconds, then try again. ({status})',{status:reply.status||reply.code||reply.outcome}));
 }).catch(function(){actionUnconfirmed(a);});}

// Reveal toggle for .secret fields (blurred by default). Auto-re-blurs after 20s so it can't be left
// revealed for a screenshot. Focusing a blurred input also un-blurs it (see info.css) so config stays editable.
function toggleReveal(){var on=document.body.classList.toggle('revealed');var b=document.getElementById('revbtn');
 if(b)b.textContent=on?i18nText('dashboard.secrets.hide','Hide'):i18nText('dashboard.secrets.reveal','Reveal');clearTimeout(window.__rev);
 if(on)window.__rev=setTimeout(function(){document.body.classList.remove('revealed');if(b)b.textContent=i18nText('dashboard.secrets.reveal','Reveal');},20000);}
// Click a single blurred value to reveal just it (toggle). Inputs reveal on focus already (info.css), so
// only handle non-input .secret spans here.
document.addEventListener('click',function(e){var s=e.target.closest&&e.target.closest('.secret');
 if(s&&s.tagName!=='INPUT')s.classList.toggle('shown');});

// Display-card diagonal: click to toggle inches <-> cm (W×H is in the title tooltip).
function diagToggle(el){el.textContent=(el.textContent.indexOf('cm')<0)?el.dataset.cm:el.dataset['in'];}

// Screenshot card: render the app-private last-successful capture immediately, then refresh in the
// background. Only swap after the new PNG has fully loaded, so a slow or failed capture never blanks
// the useful placeholder. The timestamp makes every Dashboard visit a genuinely fresh request.
function screenshotState(card){return card._screenshotState||(card._screenshotState={generation:0,tapping:false,fallbackUsed:false,objectUrl:null});}
function screenshotStatus(text,error){var status=document.getElementById('screenshot-dialog-status');if(!status)return;
 status.textContent=text||'';status.classList.toggle('error',!!error);}
// What went wrong stays said, through closing and opening again, until a new picture replaces the one it is about.
function screenshotHint(newPicture){var status=document.getElementById('screenshot-dialog-status');
 if(status&&status.classList.contains('error')===!!newPicture)screenshotStatus(i18nText('dashboard.screenshot.click_to_tap','Click the screenshot to tap the panel.'),false);}
// The card's own words, and never a shimmer behind them; no words means the picture speaks.
function screenshotSay(card,text){var note=card.querySelector('.shot-note'),sc=card.querySelector('.shot');
 var state=screenshotState(card);clearTimeout(state.slow);state.waiting=false;if(note)note.textContent=text;if(sc)sc.classList.toggle('failed',!!text);scheduleDashboardColumnAlignment();}
// A panel may need up to its whole time limit for a picture: its reader gets words after five seconds.
// One wait runs from the first request until its outcome is said, however many requests that takes. Words already said
// stay until a picture, a new reason, this timer or the reader's own Refresh replaces them.
function awaitScreenshot(card){var state=screenshotState(card);if(state.waiting)return;state.waiting=true;
 state.slow=setTimeout(function(){screenshotSay(card,i18nText('dashboard.screenshot.waiting','The panel has not sent a new picture yet.'));state.waiting=true;},5000);}
function screenshotReason(outcome){
 if(outcome==='view_only')return i18nText('dashboard.screenshot.view_only',"To see the panel's screen, open the panel from Panel Assistant in Home Assistant.");
 if(outcome==='screen_off')return i18nText('dashboard.screenshot.screen_off',"The panel's screen is off, so it cannot send a new picture.");
 if(outcome==='lost')return i18nText('dashboard.screenshot.not_received',"The panel's picture did not reach this browser.");
 return i18nText('dashboard.screenshot.capture_failed','The panel could not take a picture of its screen.');}
function installScreenshotBlob(card,blob,generation,headers,seedCache){
 var state=screenshotState(card),sc=card.querySelector('.shot'),im=sc&&sc.querySelector('img');
 if(!im||generation!==state.generation)return Promise.resolve(false);
 var objectUrl=URL.createObjectURL(blob);
 return new Promise(function(resolve){var next=new Image();
  next.onload=function(){
   if(generation!==state.generation){URL.revokeObjectURL(objectUrl);resolve(false);return;}
   var previous=state.objectUrl;state.objectUrl=objectUrl;
   im.onload=function(){sc.classList.add('loaded');};im.src=objectUrl;screenshotSay(card,'');
   var dialogImage=document.getElementById('screenshot-dialog-image');
   if(dialogImage)dialogImage.src=objectUrl;
   screenshotHint(true);
   var id=seedCache&&headers&&headers.get('X-ha-paneld-Screenshot-Id');
   if(id&&/^[0-9a-f]{64}$/.test(id))PT.request('screenshot',{cached:id}).catch(function(){});
   // Keep the displayed URL alive for modal reopen and slow target-image decode; release only the
   // previously displayed blob after this replacement has been predecoded successfully.
   if(previous)URL.revokeObjectURL(previous);resolve(true);
  };
  next.onerror=function(){URL.revokeObjectURL(objectUrl);resolve(false);};next.src=objectUrl;
 });
}
// Resolves to what the refresh came to: 'updated', a reason screenshotReason names, or null when a tap overtook it.
function refreshScreenshot(card,automatic){
 var sc=card&&card.querySelector('.shot'),im=sc&&sc.querySelector('img');if(!im)return Promise.resolve(null);
 var state=screenshotState(card);if(state.tapping)return Promise.resolve(null);
 if(im.dataset.refreshing==='1')return state.refresh;
 var generation=++state.generation;im.dataset.refreshing='1';if(!automatic)screenshotSay(card,'');awaitScreenshot(card);
 state.refresh=PT.request('screenshot',{t:Date.now()}).then(function(r){
  if(r.outcome!=='applied')return restOff(r)?'view_only':r.result==='screenshot-screen-off\n'?'screen_off':r.result==='screenshot-unavailable\n'?'failed':'lost';
  return installScreenshotBlob(card,r.result,generation,replyHeaders(r),true).then(function(updated){return updated?'updated':'lost';});})
 .catch(function(){return 'lost';})
 .then(function(outcome){if(generation!==state.generation)return null;im.dataset.refreshing='0';
  if(outcome!=='updated')screenshotSay(card,screenshotReason(outcome));
  if(outcome!=='updated')screenshotStatus(outcome==='view_only'?screenshotReason(outcome):i18nText('dashboard.screenshot.refresh_failed','The screenshot could not be refreshed, so this is the previous one. Try again.'),true);
  return outcome;});
 return state.refresh;
}
function showAndRefreshScreenshot(card,cachedUrl){
 var im=card&&card.querySelector('img');if(!im)return;
 if(!im.getAttribute('src')&&cachedUrl){if(document.body.hasAttribute('data-ui-relay'))showCachedScreenshot(card,cachedUrl);else im.src=cachedUrl;}
 // The page's own request comes once: facts that arrive after it was answered do not ask for the same picture again.
 if(!screenshotState(card).generation)refreshScreenshot(card,true);
}
// In the sidebar only the transport reaches the panel, so the last capture comes through it, by its id, as the
// placeholder the LAN page shows from its URL: a live capture that fails or is slow then leaves it in place.
function showCachedScreenshot(card,cachedUrl){
 var id=/[?&]cached=([0-9a-f]{64})/.exec(cachedUrl),state=screenshotState(card),sc=card.querySelector('.shot'),im=sc&&sc.querySelector('img');
 if(!id||!im)return;
 PT.request('screenshot',{cached:id[1]}).then(function(r){
  if(r.outcome!=='applied'||!(r.result instanceof Blob)||state.objectUrl)return;
  var url=URL.createObjectURL(r.result),next=new Image();
  next.onload=function(){
   // A live capture that arrived first is newer: it stays.
   if(state.objectUrl){URL.revokeObjectURL(url);return;}
   state.objectUrl=url;
   im.onload=function(){sc.classList.add('loaded');};im.src=url;
  };
  next.onerror=function(){URL.revokeObjectURL(url);};next.src=url;
 }).catch(function(){});
}

// The loaded screenshot opens in a native modal dialog. The original anchor remains the deliberately
// boring fallback for missing/broken images, modifier clicks and browsers without <dialog> support.
function screenshotLoaded(shot,im){return !!(shot&&im&&shot.classList.contains('loaded')&&im.complete&&im.naturalWidth&&im.naturalHeight);}
function screenshotTapPoint(ev,im){var r=im&&im.getBoundingClientRect(),nw=im&&im.naturalWidth,nh=im&&im.naturalHeight;
 if(!r||!nw||!nh||r.width<=0||r.height<=0)return null;
 var px=ev.clientX-r.left,py=ev.clientY-r.top;
 if(px<0||py<0||px>=r.width||py>=r.height)return null;
 return{x:Math.max(0,Math.min(nw-1,Math.floor(px*nw/r.width))),y:Math.max(0,Math.min(nh-1,Math.floor(py*nh/r.height)))};
}
function screenshotTrace(dialog,headers){
 [['inputId','X-ha-paneld-Input-Id'],['inputRoute','X-ha-paneld-Input-Route'],
  ['screenshotRoute','X-ha-paneld-Screenshot-Route'],['screenshotId','X-ha-paneld-Screenshot-Id']]
  .forEach(function(item){var value=headers.get(item[1]);if(value)dialog.dataset[item[0]]=value;});
}
function clearScreenshotTrace(dialog){['inputId','inputRoute','screenshotRoute','screenshotId'].forEach(function(key){delete dialog.dataset[key];});}
function fallbackScreenshot(card,dialog,generation,tapConfirmed){var state=screenshotState(card);if(state.fallbackUsed)return Promise.resolve(false);
 state.fallbackUsed=true;screenshotStatus(tapConfirmed?i18nText('dashboard.screenshot.tap_completed_capturing','Tap completed; capturing a fresh screenshot…'):i18nText('dashboard.screenshot.outcome_unknown_capturing','Tap outcome unknown; capturing the current panel…'),false);
 return new Promise(function(resolve){setTimeout(resolve,250);}).then(function(){
  return PT.request('screenshot',{t:Date.now()});
 }).then(function(r){if(r.outcome!=='applied')throw new Error('capture failed');var headers=replyHeaders(r);screenshotTrace(dialog,headers);
   return installScreenshotBlob(card,r.result,generation,headers);
 }).then(function(updated){screenshotStatus(updated?(tapConfirmed?i18nText('dashboard.screenshot.updated','Screenshot updated.'):i18nText('dashboard.screenshot.outcome_unknown_refreshed','The panel did not confirm the tap. This screenshot is new, so check it before you tap again.')):
  (tapConfirmed?i18nText('dashboard.screenshot.tap_completed_update_failed','The tap was sent to the panel, but this picture is from before it. Select Refresh to see the result.'):i18nText('dashboard.screenshot.outcome_unknown_update_failed','The panel did not confirm the tap, and this picture is from before it. Select Refresh and check the panel before you tap again.')),!updated);return updated;})
 .catch(function(){screenshotStatus(tapConfirmed?i18nText('dashboard.screenshot.tap_completed_update_failed','The tap was sent to the panel, but this picture is from before it. Select Refresh to see the result.'):i18nText('dashboard.screenshot.outcome_unknown_update_failed','The panel did not confirm the tap, and this picture is from before it. Select Refresh and check the panel before you tap again.'),true);return false;});
}
function sendScreenshotTap(ev,card,dialog,image){
 if(!ev||ev.detail<=0||ev.button!==0||ev.ctrlKey||ev.metaKey||ev.shiftKey||ev.altKey)return;
 var point=screenshotTapPoint(ev,image);if(!point)return;ev.preventDefault();
 var state=screenshotState(card);if(state.tapping)return;
 state.tapping=true;state.fallbackUsed=false;var generation=++state.generation;
 clearScreenshotTrace(dialog);
 var cardImage=card.querySelector('.shot img');if(cardImage)cardImage.dataset.refreshing='0';
 image.classList.add('pending');screenshotStatus(i18nText('dashboard.screenshot.sending_tap','Sending tap…'),false);
 // The server owns the tap/capture completion deadline and response grace. Do not abandon a slow helper or
 // accessibility route early and race its eventual tap with the safe fallback screenshot.
 PT.request('input',{x:point.x,y:point.y,capture:1},{deadline_ms:60000})
 .then(function(r){var headers=replyHeaders(r);screenshotTrace(dialog,headers);
  var route=headers.get('X-ha-paneld-Input-Route');
  if(r.outcome!=='applied'){var e=new Error('tap request failed');e.status=r.code||r.outcome;e.outcome=r.outcome;e.tapConfirmed=!!route;
   e.code=r.result&&typeof r.result==='object'?r.result.error:undefined;throw e;}
  var blob=r.result;if(!blob||typeof blob!=='object'||String(blob.type||'').toLowerCase().indexOf('image/png')<0){
   var bad=new Error('capture response was not a PNG');bad.tapConfirmed=true;throw bad;}
  return installScreenshotBlob(card,blob,generation,headers);
 }).then(function(updated){screenshotStatus(updated?i18nText('dashboard.screenshot.updated','Screenshot updated.'):i18nText('dashboard.screenshot.tap_completed_update_failed','The tap was sent to the panel, but this picture is from before it. Select Refresh to see the result.'),!updated);
  if(!updated)return fallbackScreenshot(card,dialog,generation,true);return true;
 }).catch(function(error){
  // A route header proves execution reached a tap route; completion-unknown and network/abort failures
  // are ambiguous. Queue expiry is explicitly not a tap and must not masquerade as success.
  if(error.tapConfirmed||error.code==='completion-unknown')return fallbackScreenshot(card,dialog,generation,!!error.tapConfirmed);
  if(error.status==null)return fallbackScreenshot(card,dialog,generation,false);
  var refused=error.outcome==='refused'||error.code==='tap-expired'||error.code==='control-plane-stopping';
  screenshotStatus(error.code==='rest_api_off'?viewOnlyText():refused?i18nText('dashboard.screenshot.tap_rejected','The tap was not carried out. Wait a moment, then tap again.'):i18nText('dashboard.screenshot.tap_unconfirmed','The panel could not confirm the tap. Select Refresh and check the picture before you tap again.'),true);return false;
 }).then(function(){if(generation===state.generation){state.tapping=false;image.classList.remove('pending');}});
}
// From the keyboard: the arrow keys move a cross over the picture and Enter taps the panel there.
function screenshotCross(card,dialog,image){
 var cross=document.createElement('span'),x=.5,y=.5,moves={ArrowLeft:[-1,0],ArrowRight:[1,0],ArrowUp:[0,-1],ArrowDown:[0,1]};
 cross.className='screenshot-dialog-cross';cross.setAttribute('aria-hidden','true');
 function within(value){return Math.max(0,Math.min(.999,value));}
 function place(){cross.style.left=x*100+'%';cross.style.top=y*100+'%';}
 place();image.tabIndex=0;image.setAttribute('role','button');image.setAttribute('aria-describedby','screenshot-dialog-status');
 // Only the plain hint makes way: a refresh or tap that failed stays said.
 image.addEventListener('focus',function(){var status=document.getElementById('screenshot-dialog-status');if(image.matches(':focus-visible')&&status&&status.textContent===i18nText('dashboard.screenshot.click_to_tap','Click the screenshot to tap the panel.'))screenshotStatus(i18nText('dashboard.screenshot.keys','Move the cross with the arrow keys, or hold Shift for small steps. Press Enter to tap the panel there.'),false);});
 image.addEventListener('keydown',function(ev){
  if(ev.ctrlKey||ev.metaKey||ev.altKey)return;
  var move=moves[ev.key],step=ev.shiftKey?.01:.05;
  if(move){ev.preventDefault();x=within(x+move[0]*step);y=within(y+move[1]*step);place();return;}
  if(ev.key!=='Enter'&&ev.key!==' ')return;
  ev.preventDefault();if(ev.repeat)return;
  var box=image.getBoundingClientRect();
  sendScreenshotTap({detail:1,button:0,clientX:box.left+x*box.width,clientY:box.top+y*box.height,preventDefault:function(){}},card,dialog,image);
 });
 return cross;
}
function createScreenshotDialog(card,shot){
 var dialog=document.createElement('dialog');dialog.id='screenshot-dialog';dialog.className='screenshot-dialog';
 var bar=document.createElement('div');bar.className='screenshot-dialog-bar';
 var title=document.createElement('h2');title.id='screenshot-dialog-title';title.textContent=i18nText('dashboard.screenshot.dialog_title','Screenshot · live panel');bar.appendChild(title);
 var refresh=document.createElement('button');refresh.type='button';refresh.className='pbtn screenshot-dialog-refresh';refresh.textContent=i18nText('dashboard.screenshot.refresh','Refresh');
 refresh.addEventListener('click',function(){
  if(screenshotState(card).tapping)return;
  screenshotStatus(i18nText('dashboard.screenshot.refreshing','Refreshing screenshot…'),false);
  refreshScreenshot(card).then(function(outcome){if(outcome==='updated')screenshotStatus(i18nText('dashboard.screenshot.updated','Screenshot updated.'),false);});});
 bar.appendChild(refresh);
 var close=document.createElement('button');close.type='button';close.className='pbtn screenshot-dialog-close';close.textContent=i18nText('dashboard.screenshot.close','Close');
 close.addEventListener('click',function(){dialog.close();});bar.appendChild(close);dialog.appendChild(bar);
 var frame=document.createElement('div');frame.className='screenshot-dialog-frame';
 var image=document.createElement('img');image.id='screenshot-dialog-image';image.alt=i18nText('dashboard.screenshot.image_alt','Live panel screenshot');image.draggable=false;
 image.addEventListener('click',function(ev){sendScreenshotTap(ev,card,dialog,image);});
 var picture=document.createElement('div');picture.className='screenshot-dialog-picture';picture.appendChild(image);picture.appendChild(screenshotCross(card,dialog,image));
 frame.appendChild(picture);dialog.appendChild(frame);
 dialog.setAttribute('aria-labelledby',title.id);
 var status=document.createElement('p');status.id='screenshot-dialog-status';status.className='screenshot-dialog-status';
 status.setAttribute('role','status');status.setAttribute('aria-live','polite');dialog.appendChild(status);
 dialog.addEventListener('close',function(){shot.focus();});document.body.appendChild(dialog);card._screenshotDialog=dialog;return dialog;
}
function destroyScreenshotOverlay(card){
 var dialog=card&&card._screenshotDialog;
 if(dialog){if(dialog.open)dialog.close();dialog.remove();card._screenshotDialog=null;}
}
function setupScreenshotOverlay(){var card=document.getElementById('shotcard'),shot=card&&card.querySelector('.shot'),im=shot&&shot.querySelector('img');
 if(!card||!shot||!im||card._screenshotDialog||typeof HTMLDialogElement==='undefined'||typeof HTMLDialogElement.prototype.showModal!=='function')return;
 var dialog=createScreenshotDialog(card,shot);
 shot.addEventListener('click',function(ev){
  if(ev.button!==0||ev.ctrlKey||ev.metaKey||ev.shiftKey||ev.altKey||!screenshotLoaded(shot,im))return;
  ev.preventDefault();document.getElementById('screenshot-dialog-image').src=im.currentSrc||im.src;
  screenshotHint(false);
  if(!dialog.open){dialog.showModal();dialog.querySelector('.screenshot-dialog-close').focus();}
 });
}
setupScreenshotOverlay();

// Dashboard hydration: the shell now renders instantly (the probe-backed values used to block the
// whole page ~12s on PX30). When the server marked the page stale/cold (body data-hydrate="cold" or "1"),
// read `info` — ready-to-inject HTML fragments rendered by the same Kotlin as the warm
// server render — and fill the facts/value/capabilities tables, banners, controls and screenshot.
function localizedInfoArgs(){var locale=window.HaI18n&&typeof window.HaI18n.locale==='string'?window.HaI18n.locale:'';
 return /^[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*$/.test(locale)?{lang:locale}:{};}
(function(){
 if(document.body.getAttribute('data-hydrate')!=='1'&&document.body.getAttribute('data-hydrate')!=='cold')return;
 function apply(d){
  // The sidebar shell learns about the camera and profile here. A LAN page already renders them.
  var pn=document.getElementById('profnote');if(pn&&typeof d.profileNote==='string')pn.innerHTML=d.profileNote;
  var cam=document.getElementById('camzone');if(cam&&typeof d.camera==='string'){cam.insertAdjacentHTML('afterend',d.camera);cam.remove();cameraCard('camtbl','camhdr');}
  var bz=document.getElementById('bannerzone');if(bz&&typeof d.banners==='string')bz.innerHTML=d.banners;
  Object.keys(d.cards||{}).forEach(function(id){var el=document.getElementById(id);if(!el)return;
   var card=el.closest('.card');
   if(d.cards[id]&&d.cards[id].trim()){if(id==='shotcard')destroyScreenshotOverlay(card);el.innerHTML=d.cards[id];if(card)card.style.display='';}
   else if(card){card.style.display='none';}});          // probe says this card has nothing to show
  var cz=document.getElementById('ctlzone');if(cz&&d.controls){cz.innerHTML=d.controls;fitControls();}
  var sc=document.getElementById('shotcard');
  if(sc){if(d.shot){showAndRefreshScreenshot(sc,d.shotCached);}
   else screenshotSay(sc,i18nText('dashboard.screenshot.not_supported','This panel cannot take pictures of its screen.'));}
  setupScreenshotOverlay();scheduleDashboardColumnAlignment();
  cardSizeSourceReady('info');
 }
 // One-off read with a named retry (3 s, up to 10 more tries) while the panel's probes are still warming.
 function hydrate(tries){PT.request('info',localizedInfoArgs()).then(function(r){if(r.outcome!=='applied')throw new Error(r.code||r.outcome);return r.result;}).then(apply)
  .catch(function(error){if(tries>0)setTimeout(function hydrateRetry(){hydrate(tries-1);},3000);
   else if(document.body.getAttribute('data-hydrate')==='cold')window.HaI18n.pageFailure('info · '+error);});}
 hydrate(10);
})();
// A warm server render does not run hydration, so explicitly start its background refresh too. A
// cold shell may already show its disk-persisted placeholder, but hydration must confirm capture
// access before that shell starts a privileged request. Its reader gets words meanwhile if that takes long.
(function(){var sc=document.getElementById('shotcard');if(!sc)return;
 if(sc.getAttribute('data-capture-ok')==='1')showAndRefreshScreenshot(sc,sc.getAttribute('data-cached-shot')||'');
 else if(!sc.querySelector('.shot.failed'))awaitScreenshot(sc);})();
