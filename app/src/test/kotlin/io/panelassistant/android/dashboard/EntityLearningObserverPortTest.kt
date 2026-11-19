package io.panelassistant.android.dashboard

import io.panelassistant.android.HaPaneldV2Protocol
import io.panelassistant.android.testsupport.Node
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class EntityLearningObserverPortTest {
    private val setup = """
        const assert=require('node:assert/strict'),vm=require('node:vm');
        const timers=[],messages=[],microtasks=[],cleared=[];
        const value={state:'on'},states={'light.a':value,'light.b':{state:'off'}};
        const root={hass:{states}};
        const host={location:{href:'https://ha.example/lovelace/0'},
          document:{querySelector(){return root}},
          setInterval(fn,ms){timers.push([fn,ms]);return timers.length},
          clearInterval(id){cleared.push(id)},
          queueMicrotask(fn){microtasks.push(fn)},
          haPaneldV2:{postMessage(raw){messages.push(raw)}},URL,console};
        function Native(){}
        Native.prototype.send=function(){};Native.prototype.addEventListener=function(){};
        Native.CONNECTING=0;Native.OPEN=1;Native.CLOSING=2;Native.CLOSED=3;
        host.WebSocket=Native;host.window=host;
        const context=vm.createContext(host);
        const flush=()=>timers.find(([,ms])=>ms===2000)[0]();
        const poll=()=>timers.find(([,ms])=>ms===1000)[0]();
        const drain=()=>{while(microtasks.length)microtasks.shift()()};
    """.trimIndent()

    @Test fun readOwnersAreCapturedBeforeAccumulationAndOldProxiesKeepTheirOwner() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example", observerPortName = "observerPort")
        val (code, output) = Node.run(stdin = """
            $setup
            const a=Object.freeze({load:'a'}),b=Object.freeze({load:'b'}),reads=[],callbacks=[];
            let owner=a,arm;
            host.observerPort={bind(fn){arm=fn},owner(){return owner},
              read(captured,id,present){reads.push([captured,id,present])},
              flush(raw){callbacks.push(raw)},drop(){throw Error('unexpected drop')},stop(){throw Error('unexpected stop')}};
            vm.runInContext(${org.json.JSONObject.quote(script)},context);
            assert.equal(typeof arm,'function');
            assert.equal(host.__panelAssistantWebView,true,'opt-in native script marks its own WebView explicitly');
            poll();const old=root.hass.states;
            assert.equal(old['light.a'],value);
            assert.equal('sensor.missing' in old,false);
            owner=b;arm(root,root.hass);const current=root.hass.states;
            assert.notEqual(current,old);
            assert.equal(current['light.b'],states['light.b']);
            assert.equal(old['light.a'],value);
            assert.equal(reads.length,4,'all reads are recorded before a flush');
            assert.equal(reads[0][0],a);assert.equal(reads[1][0],a);
            assert.equal(reads[2][0],b);assert.equal(reads[3][0],a,'retained old proxy cannot acquire the latest owner');
            assert.deepEqual(reads.map(([,id,present])=>[id,present]),[
              ['light.a',true],['sensor.missing',false],['light.b',true],['light.a',true]]);
            flush();
            const expected=JSON.stringify({type:'entityLearningAccesses',payload:{accessed:{'light.a':2,'light.b':1},missing:['sensor.missing']}});
            assert.deepEqual(callbacks,[expected]);assert.deepEqual(messages,[expected],'port receives the exact unchanged legacy wrapper');
            Object.keys(current);drain();
            const before=reads.length;
            assert.equal(current[Symbol.toStringTag],undefined);
            assert.equal(reads.length,before,'non-entity properties are not observations');
            owner=a;arm(root,root.hass);root.hass.states['light.b'];
            assert.equal(reads.length,before+1,'forced wrapping unwraps own proxy instead of stacking get traps');
            assert.equal(reads.at(-1)[0],a);
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun failingPortDetachesOnceAndLeavesReadsAndLegacyCallbacksWorking() {
        Node.assumeAvailable()
        for (fault in listOf("bind", "owner", "read", "flush", "drop")) {
            val script = EntityLearningProtocol.documentStartScript("https://ha.example", observerPortName = "observerPort")
            val (code, output) = Node.run(stdin = """
                $setup
                let stopped=0,faultCalls=0;
                host.observerPort={bind(){},owner(){return Object.freeze({load:'a'})},read(){},flush(){},drop(){},
                  stop(reason){stopped++;assert.equal(reason,'collector_$fault')}};
                host.observerPort['$fault']=function(){faultCalls++;throw Error('deliberately broken observer')};
                vm.runInContext(${org.json.JSONObject.quote(script)},context);
                poll();assert.equal(root.hass.states['light.a'],value);
                if('$fault'==='drop'){
                  for(let i=0;i<${EntityLearningProtocol.MAX_OBSERVER_ACCESS_IDS + 1};i++){
                    const id='sensor.item_'+i;states[id]={state:i};root.hass.states[id];
                  }
                }
                flush();
                assert.equal(root.hass.states['light.b'],states['light.b']);flush();poll();
                assert.equal(stopped,1,'failure detaches and stops the optional port once');
                assert.equal(faultCalls,1,'a broken optional port is not retried');
                assert.ok(messages.length>=1,'legacy callbacks continue');
                assert.equal(JSON.parse(messages.at(-1)).payload.accessed['light.b'],1);
            """.trimIndent())
            assertEquals("fault=$fault: $output", 0, code)
        }
    }

    @Test fun accessOnlyUsesInjectedSinkAndStopsTransparentlyWithoutTouchingWebSocketOrMetrics() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example", observerPortName = "observerPort", accessOnly = true)
        val (code, output) = Node.run(stdin = """
            $setup
            const callbacks=[],reads=[];let arm,stop;
            host.observerPort={bind(wrap,teardown){arm=wrap;stop=teardown},owner(){return 'load-a'},
              read(owner,id,present){reads.push([owner,id,present])},flush(raw){callbacks.push(raw)},drop(){},stop(){}};
            vm.runInContext(${org.json.JSONObject.quote(script)},context);
            assert.equal(host.WebSocket,Native,'access-only mode does not wrap transport');
            assert.equal(host.__panelAssistantWebView,undefined,'browser access-only collector does not claim to be a panel');
            assert.deepEqual(timers.map(([,ms])=>ms).sort(),[1000,2000],'no metric timer');
            poll();const retained=root.hass.states;
            assert.equal(retained['light.a'],value);flush();
            assert.equal(callbacks.length,1);assert.equal(messages.length,0,'browser sink never dispatches into a panel bridge');
            assert.equal(JSON.parse(callbacks[0]).type,'entityLearningAccesses');
            stop();assert.equal(cleared.length,2,'teardown clears both access timers');
            const count=reads.length;
            assert.equal(retained['light.b'],states['light.b']);
            assert.equal('sensor.missing' in retained,false);poll();flush();arm(root,root.hass);
            assert.equal(reads.length,count,'held proxies remain transparent after teardown');
            assert.equal(callbacks.length,1);
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun accessOnlyPortErrorStopsCollectionAndAbsentPortDoesNoWork() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example", observerPortName = "observerPort", accessOnly = true)
        val (code, output) = Node.run(stdin = """
            $setup
            let stopped=0,readCount=0;
            host.observerPort={bind(){},owner(){return 'load-a'},read(){readCount++;throw Error('broken')},
              flush(){throw Error('must not flush')},drop(){},stop(){stopped++}};
            vm.runInContext(${org.json.JSONObject.quote(script)},context);
            poll();const held=root.hass.states;
            assert.equal(held['light.a'],value);assert.equal(held['light.b'],states['light.b']);flush();poll();
            assert.equal(stopped,1);assert.equal(readCount,1);assert.equal(cleared.length,2);
            assert.equal(messages.length,0);
            const emptyTimers=[],fresh={window:null,document:host.document,WebSocket:Native,
              setInterval(){emptyTimers.push(1)},clearInterval(){},queueMicrotask(){}};fresh.window=fresh;
            vm.runInNewContext(${org.json.JSONObject.quote(script)},fresh);
            assert.equal(emptyTimers.length,0,'missing injected port is inert');
        """.trimIndent())
        assertEquals(output, 0, code)
        val error = runCatching { EntityLearningProtocol.documentStartScript("https://ha.example", accessOnly = true) }.exceptionOrNull()
        assertEquals(IllegalArgumentException::class.java, error?.javaClass)
    }

    @Test fun optionalPortSerializationFailureAndAsyncHooksStopWithoutEscaping() {
        Node.assumeAvailable()
        for (accessOnly in listOf(false, true)) for (fault in listOf("serialization", "async")) {
            val script = EntityLearningProtocol.documentStartScript("https://ha.example", observerPortName = "observerPort", accessOnly = accessOnly)
            val (code, output) = Node.run(stdin = """
                $setup
                let stopped=0,reason;
                host.observerPort={bind(){},owner(){return 'load-a'},read(){},flush(){},drop(){},stop(value){stopped++;reason=value}};
                if('$fault'==='async')host.observerPort.read=()=>Promise.reject(Error('rejected port'));
                vm.runInContext(${org.json.JSONObject.quote(script)},context);
                poll();assert.equal(root.hass.states['light.a'],value);
                if('$fault'==='serialization')vm.runInContext("JSON.stringify=()=>{throw Error('broken serialization')}",context);
                assert.doesNotThrow(flush);
                assert.equal(stopped,1);assert.equal(cleared.length,${if (accessOnly) 2 else 0});
                assert.equal(reason,'$fault'==='async'?'collector_read':'collector_flush');
                assert.equal(root.hass.states['light.b'],states['light.b']);
                setImmediate(()=>assert.equal(stopped,1,'rejected hook promise is consumed without retry'));
            """.trimIndent())
            assertEquals("accessOnly=$accessOnly fault=$fault: $output", 0, code)
        }
    }

    @Test fun optionalPortBatchesLongIdsBeforeReadProjectionAndFitsActualTypedParser() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example", observerPortName = "observerPort")
        val (code, output) = Node.run(stdin = """
            $setup
            const a=Object.freeze({load:'a'}),b=Object.freeze({load:'b'}),callbacks=[],owners=[];
            let owner=a,arm,pending=[];
            const entityId=(kind,index)=>'sensor.'+(kind+'_'+index+'_').padEnd(233,'x');
            const ids=Array.from({length:700},(_,i)=>entityId('present',i));
            const absent=Array.from({length:240},(_,i)=>entityId('absent',i));
            ids.forEach((id,i)=>states[id]={state:String(i)});
            host.observerPort={bind(fn){arm=fn},owner(){return owner},
              read(captured,id,present){pending.push({captured,id,present});owners.push({captured,id,present})},
              flush(raw){
                const message=JSON.parse(raw),projected={},missing=new Set();
                for(const event of pending){
                  if(event.present)projected[event.id]=(projected[event.id]||0)+1;
                  else missing.add(event.id);
                }
                assert.deepEqual(message.payload.accessed,projected,'preflush must precede the next read-side projection');
                assert.deepEqual(message.payload.missing,[...missing]);
                callbacks.push(raw);pending=[];
              },drop(){throw Error('unexpected loss')},stop(){throw Error('unexpected stop')}};
            vm.runInContext(${JSONObject.quote(script)},context);
            poll();const old=root.hass.states;
            for(let i=0;i<300;i++){assert.equal(old[ids[i]],states[ids[i]]);assert.equal(ids[i] in old,true)}
            owner=b;arm(root,root.hass);const current=root.hass.states;
            for(let i=300;i<700;i++){assert.equal(current[ids[i]],states[ids[i]]);assert.equal(ids[i] in current,true)}
            assert.equal(old[ids[0]],states[ids[0]],'retained old proxy still returns the same value');
            for(const id of absent){assert.equal(id in current,false);assert.equal(current[id],undefined)}
            delete states[ids[1]];assert.equal(ids[1] in current,false,'present and missing memberships are distinct');
            assert.ok(callbacks.length>1,'the read loop emits bounded batches before the timer runs');
            flush();
            assert.ok(callbacks.every(raw=>raw.length<=64*1024),'whole typed wrapper must fit the conservative callback budget');
            assert.ok(callbacks.length>1,'large callback is emitted as bounded batches before the timer');
            assert.deepEqual(messages,callbacks,'legacy bridge receives each exact typed wrapper unchanged');
            assert.equal(pending.length,0);
            assert.equal(owners.length,1882);
            for(const event of owners){
              const expected=event.id===ids[1]&&!event.present?b:ids.slice(0,300).includes(event.id)?a:b;
              assert.equal(event.captured,expected,'a batch boundary cannot stamp the latest owner onto an old proxy');
            }
            console.log(JSON.stringify(callbacks));
        """.trimIndent())
        assertEquals(output, 0, code)
        val callbacks = JSONArray(output.trim())
        val counts = mutableMapOf<String, Long>()
        val missing = mutableSetOf<String>()
        for (index in 0 until callbacks.length()) {
            val raw = callbacks.getString(index)
            assertEquals(true, raw.length <= 64 * 1024)
            val parsed = HaPaneldV2Protocol.parse(raw)
            assertEquals(HaPaneldV2Protocol.Incoming.EntityLearningAccesses::class.java, parsed.javaClass)
            val (read, absent) = EntityLearningProtocol.parseAccessBatch((parsed as HaPaneldV2Protocol.Incoming.EntityLearningAccesses).payload)
            read.forEach { (id, count) -> counts[id] = (counts[id] ?: 0) + count }
            missing += absent
        }
        fun entityId(kind: String, index: Int) = "sensor." + "${kind}_${index}_".padEnd(233, 'x')
        assertEquals((0 until 700).associate { entityId("present", it) to if (it == 0) 3L else 2L }, counts)
        assertEquals((0 until 240).map { entityId("absent", it) }.toSet() + entityId("present", 1), missing)
    }

    @Test fun failingAutomaticFlushStopsAccessOnlyObserverAndPreservesPageErrors() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example", observerPortName = "observerPort", accessOnly = true)
        for (fault in listOf("serialization", "sink")) {
            val (code, output) = Node.run(stdin = """
                $setup
                const callbacks=[],ids=Array.from({length:700},(_,i)=>'sensor.'+('item_'+i+'_').padEnd(233,'x'));
                ids.forEach((id,i)=>states[id]={state:String(i)});
                const originalError=Error('page getter failed');
                Object.defineProperty(states,'sensor.throw',{get(){throw originalError}});
                let stopped=0,readCount=0,flushCount=0;
                host.observerPort={bind(){},owner(){return 'load-a'},read(){readCount++},
                  flush(raw){flushCount++;callbacks.push(raw);if('$fault'==='sink')throw Error('broken sink')},
                  drop(){throw Error('unexpected drop')},stop(){stopped++}};
                vm.runInContext(${JSONObject.quote(script)},context);
                poll();const held=root.hass.states;
                if('$fault'==='serialization')vm.runInContext("JSON.stringify=()=>{throw Error('broken serialization')}",context);
                for(const id of ids)assert.equal(held[id],states[id],'auto-flush failures do not escape a page read');
                assert.equal(stopped,1,'first automatic flush failure stops the optional observer once');
                assert.equal(cleared.length,2);
                assert.ok(readCount>0&&readCount<ids.length,'automatic flush fails while still inside the natural read loop');
                assert.equal(flushCount,'$fault'==='sink'?1:0);
                assert.ok(callbacks.every(raw=>raw.length<=64*1024));
                assert.doesNotThrow(flush);assert.equal(messages.length,0);
                assert.throws(()=>held['sensor.throw'],error=>error===originalError,'original page errors retain their identity');
                assert.equal(stopped,1);
            """.trimIndent())
            assertEquals("fault=$fault: $output", 0, code)
        }
    }

    @Test fun reentrantReadFromAutomaticFlushStopsObservationAndReturnsTheOriginalState() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example", observerPortName = "observerPort", accessOnly = true)
        val (code, output) = Node.run(stdin = """
            $setup
            const ids=Array.from({length:700},(_,i)=>'sensor.'+('item_'+i+'_').padEnd(233,'x'));
            ids.forEach((id,i)=>states[id]={state:String(i)});
            let held,stopped=0,reason,readCount=0,flushCount=0;
            host.observerPort={bind(){},owner(){return 'load-a'},read(){readCount++},
              flush(raw){
                flushCount++;assert.ok(raw.length<=64*1024);
                assert.equal(held['light.a'],value,'reentrant page reads retain their original value');
              },drop(){throw Error('unexpected drop')},stop(value){stopped++;reason=value}};
            vm.runInContext(${JSONObject.quote(script)},context);
            poll();held=root.hass.states;
            for(const id of ids)assert.equal(held[id],states[id]);
            assert.equal(stopped,1,'reentrant state observation must fail-stop the optional observer');
            assert.equal(reason,'collector_reentrant');
            assert.equal(flushCount,1);assert.ok(readCount>0&&readCount<ids.length);
            assert.equal(cleared.length,2);assert.equal(messages.length,0);
            flush();poll();assert.equal(held['light.a'],value);assert.equal(stopped,1);assert.equal(flushCount,1);
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun absentPortPreservesDefaultBehaviorAndRejectsUnsafePropertyNames() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example")
        assertFalse(script.contains("callObserverPort"))
        val (code, output) = Node.run(stdin = """
            $setup
            Object.defineProperty(host,'observerPort',{get(){throw Error('default script must never inspect the injected port')}});
            vm.runInContext(${org.json.JSONObject.quote(script)},context);
            poll();assert.equal(root.hass.states['light.a'],value);flush();
            assert.equal(host.__panelAssistantWebView,undefined,'default generation does not activate the marker');
            assert.deepEqual(messages,[JSON.stringify({type:'entityLearningAccesses',payload:{accessed:{'light.a':1},missing:[]}})]);
        """.trimIndent())
        assertEquals(output, 0, code)
        for (unsafe in listOf("", "x.y", "x'];throw new Error();//", "x".repeat(129))) {
            val error = runCatching { EntityLearningProtocol.documentStartScript("https://ha.example", observerPortName = unsafe) }.exceptionOrNull()
            assertEquals(IllegalArgumentException::class.java, error?.javaClass)
        }
    }
}
