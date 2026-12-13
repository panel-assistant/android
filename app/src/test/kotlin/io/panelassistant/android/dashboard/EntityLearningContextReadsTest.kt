package io.panelassistant.android.dashboard

import io.panelassistant.android.testsupport.Node
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Cards fed by the frontend's "states" context read through the collector's proxy, as hass.states readers do. */
class EntityLearningContextReadsTest {
    private val setup = """
        const assert=require('node:assert/strict'),vm=require('node:vm');
        const timers=[],messages=[],microtasks=[],listeners=[];
        const value={state:'on'},states={'light.a':value,'light.b':{state:'off'}};
        const root={hass:{states}};
        const host={location:{href:'https://ha.example/dashboard-x/0'},
          document:{querySelector(){return root}},
          setInterval(fn,ms){timers.push([fn,ms]);return timers.length},clearInterval(){},
          queueMicrotask(fn){microtasks.push(fn)},
          addEventListener(type,fn,capture){listeners.push([type,fn,capture])},
          haPaneldV2:{postMessage(raw){messages.push(raw)}},URL,console};
        function Native(){}
        Native.prototype.send=function(){};Native.prototype.addEventListener=function(){};
        Native.CONNECTING=0;Native.OPEN=1;Native.CLOSING=2;Native.CLOSED=3;
        host.WebSocket=Native;host.window=host;
        const context=vm.createContext(host);
        const flush=()=>timers.find(([,ms])=>ms===2000)[0]();
        const poll=()=>timers.find(([,ms])=>ms===1000)[0]();
        // A context consumer as @lit/context dispatches it; the provider then calls the event's callback.
        const request=(name,received)=>{
          const event={context:name,subscribe:true,callback:received};
          for(const [type,fn,capture] of listeners)if(type==='context-request'&&capture)fn(event);
          return event.callback;
        };
    """.trimIndent()

    @Test fun aStatesContextConsumerIsLearnedLikeAHassStatesReader() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example")
        val (code, output) = Node.run(stdin = """
            $setup
            vm.runInContext(${JSONObject.quote(script)},context);
            const got=[];
            const deliver=request('states',(map,unsubscribe)=>got.push([map,unsubscribe]));
            const dispose=()=>{};
            deliver(states,dispose);deliver(states,dispose);
            assert.equal(got.length,2);
            assert.equal(got[0][0],got[1][0],'the same states map keeps one proxy, so consumers see no spurious change');
            assert.notEqual(got[0][0],states);assert.equal(got[0][1],dispose,'the unsubscribe handle passes through');
            assert.equal(got[0][0]['light.a'],value,'the consumer reads the real state object');
            assert.equal('sensor.gone' in got[0][0],false);
            flush();
            assert.deepEqual(messages,[JSON.stringify({type:'entityLearningAccesses',payload:{accessed:{'light.a':1},missing:['sensor.gone']}})]);
            const next={...states};deliver(next,dispose);
            assert.notEqual(got[2][0],got[0][0],'a new states map is a change for the consumer');
            assert.equal(got[2][0]['light.b'],states['light.b']);
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun otherContextsAndMalformedRequestsAreUntouched() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example")
        val (code, output) = Node.run(stdin = """
            $setup
            vm.runInContext(${JSONObject.quote(script)},context);
            const original=()=>{};
            assert.equal(request('entities',original),original);
            for(const event of [null,{context:'states'},{context:'states',callback:'x'}])
              for(const [type,fn] of listeners)if(type==='context-request')fn(event);
            let got;const deliver=request('states',map=>{got=map});
            deliver(states);const proxy=got;deliver(proxy);
            assert.equal(got,proxy,'a delivered proxy is never wrapped twice');
            deliver(null);assert.equal(got,null);
            deliver(undefined);assert.equal(got,undefined);
            flush();assert.deepEqual(messages,[],'delivery alone is not a read');
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun oneConsumerCallbackGetsOneWrapperAcrossRepeatedRequests() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example")
        val (code, output) = Node.run(stdin = """
            $setup
            vm.runInContext(${JSONObject.quote(script)},context);
            const consumer=()=>{};
            assert.equal(request('states',consumer),request('states',consumer),
              'a provider keyed by callback sees one subscription when a consumer re-requests');
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun anObserverPortReadsContextStatesWithTheCurrentLoadOwner() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example", observerPortName = "observerPort",
            accessOnly = true)
        val (code, output) = Node.run(stdin = """
            $setup
            const a=Object.freeze({load:'a'}),b=Object.freeze({load:'b'}),reads=[];let owner=a,arm,stop;
            host.observerPort={bind(fn,stopped){arm=fn;stop=stopped},owner(){return owner},owned(){return true},
              read(captured,id,present){reads.push([captured,id,present])},flush(){},drop(){},stop(){}};
            vm.runInContext(${JSONObject.quote(script)},context);
            arm(root,root.hass);
            let got;const consumer=map=>{got=map},deliver=request('states',consumer);
            deliver(states);got['light.a'];
            owner=b;arm(root,root.hass);
            deliver(states);got['light.b'];
            assert.deepEqual(reads,[[a,'light.a',true],[b,'light.b',true]],'a new load re-wraps the same map with its own owner');
            stop();deliver({...states});
            const before=reads.length;got['light.a'];
            assert.equal(reads.length,before,'a stopped observer hands consumers the raw map');
        """.trimIndent())
        assertEquals(output, 0, code)
    }
    @Test fun aConsumerSubscribedBeforeTheLoadCannotSpoilTheLoadsQualifiedCallback() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example", observerPortName = "observerPort",
            accessOnly = true)
        // Source-text reason: none read; the packaged load module is imported and executed as the real port.
        val load = java.io.File("src/main/assets/entity-observer-load.mjs").absoluteFile.toURI().toString()
        val (code, output) = Node.run(stdin = """
            $setup
            (async()=>{
              const {installEntityObserverLoad}=await import(${JSONObject.quote(load)});
              host.location.pathname='/test/view';
              // Core answers each request with a new object.
              root.hass.connection={sendMessagePromise:async()=>({views:[{cards:[{type:'entity',entity:'light.a'}]}]})};
              class Panel{
                constructor(){this.hass=root.hass;this.urlPath='test';this.isConnected=true;this.lovelace={editMode:false}}
                async _fetchConfig(force=false){
                  const raw=await this.hass.connection.sendMessagePromise({type:'lovelace/config',url_path:this.urlPath,force});
                  this._setLovelaceConfig(raw,raw);return raw;
                }
                _setLovelaceConfig(_fresh,raw){this.lovelace.rawConfig=raw}
              }
              const callbacks=[],retired=[];let duringCapture=()=>{};
              host.observerPort=installEntityObserverLoad({host,panelPrototype:Panel.prototype,viewForLoad:()=>'view',
                codec:async()=>({version:'pa-lovelace-source-v1',hash:'c'.repeat(64)}),
                native:{begin:async input=>{duringCapture();return {...input,handle:input.request,nonce:'n',life:1}},
                  capture:async input=>({accepted:true,handle:input.handle}),
                  callback:async input=>{callbacks.push(JSON.parse(input.raw).payload);return {accepted:true}},
                  sourceError:async input=>{retired.push(input.error);return {accepted:true}}}});
              vm.runInContext(${JSONObject.quote(script)},context);
              // A consumer outside the view subscribes before the load, another during it, before its capture.
              let early,during;const deliverEarly=request('states',map=>{early=map});deliverEarly(states);
              const deliverDuring=request('states',map=>{during=map});
              duringCapture=()=>{deliverDuring({...states})};
              await new Panel()._fetchConfig();
              assert.equal(Object.keys(during).length,2);
              during['light.b'];
              early['light.b'];
              let card;request('states',map=>{card=map})(states);
              assert.equal(card['light.a'],value,'a view card subscribes after the capture');
              deliverEarly({...states});early['light.b'];
              flush();await host.observerPort.settled();
              assert.deepEqual(retired,[]);
              assert.deepEqual(callbacks,[{accessed:{'light.a':1,'light.b':1},missing:[]}],
                'only reads through proxies made after the capture count: not the early proxy, nor the raw map handed over during the load');
              // The next load: a proxy kept from the first load stops recording, so it cannot spoil the second.
              await new Panel()._fetchConfig(true);
              let card2;request('states',map=>{card2=map})({...states});card2['light.b'];
              early['light.a'];
              flush();await host.observerPort.settled();
              assert.deepEqual(retired,['new_config_load']);
              assert.deepEqual(callbacks.at(-1),{accessed:{'light.b':1},missing:[]});
            })().catch(error=>{console.error(error);process.exitCode=1});
        """.trimIndent())
        assertEquals(output, 0, code)
    }
}
