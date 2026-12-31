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
            $liveStates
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
              // The next load: a proxy or a hass kept from the first load stops recording, so it cannot spoil the second.
              const kept=root.hass;
              await new Panel()._fetchConfig(true);
              assert.equal(kept.states['light.a'],value,'a hass kept from the first load still reads');
              let card2;request('states',map=>{card2=map})({...states});card2['light.b'];
              early['light.a'];
              flush();await host.observerPort.settled();
              assert.deepEqual(retired,['new_config_load']);
              assert.deepEqual(callbacks.at(-1),{accessed:{'light.b':1},missing:[]});
            })().catch(error=>{console.error(error);process.exitCode=1});
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    /** Home Assistant 2027.1: hass.states is a getter over the live states, and hass is not replaced when a state changes. */
    private val liveStates = """
        $setup
        const live=new Map(Object.entries(states));let record;
        const change=(id,state)=>{live.set(id,state);record=undefined};
        root.hass=Object.defineProperty({locale:'en'},'states',{enumerable:true,configurable:true,
          get:()=>record??=Object.fromEntries(live)});
        // How that frontend replaces hass when anything but a state changes.
        const updateHass=changes=>{root.hass=Object.defineProperties({},{...Object.getOwnPropertyDescriptors(root.hass),
          ...Object.getOwnPropertyDescriptors(changes)})};
    """.trimIndent()

    @Test fun liveHassStatesStayLiveAndAreLearnedForAsLongAsThePageIsOpen() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example")
        val (code, output) = Node.run(stdin = """
            $liveStates
            vm.runInContext(${JSONObject.quote(script)},context);
            poll();
            assert.equal(root.hass.states['light.a'],value);
            assert.equal(root.hass.states,root.hass.states,'unchanged states keep one identity');
            const wrapped=root.hass;poll();assert.equal(root.hass,wrapped,'hass is replaced once, not on every poll');
            const off={state:'off'};change('light.a',off);
            assert.equal(root.hass.states['light.a'],off,'a state change reaches hass.states without a new hass');
            updateHass({locale:'nl'});poll();
            assert.equal(root.hass.locale,'nl');
            change('light.a',value);assert.equal(root.hass.states['light.a'],value,'and still does after another update');
            assert.equal(root.hass.states['sensor.gone'],undefined);
            flush();
            assert.deepEqual(JSON.parse(messages[0]).payload,{accessed:{'light.a':3},missing:['sensor.gone']});
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun anObserverPortKeepsHassStatesLiveAcrossLoadsAndAfterItStops() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example", observerPortName = "observerPort",
            accessOnly = true)
        val (code, output) = Node.run(stdin = """
            $liveStates
            const a=Object.freeze({load:'a'}),b=Object.freeze({load:'b'}),reads=[];let owner=a,arm,stop;
            host.observerPort={bind(fn,stopped){arm=fn;stop=stopped},owner(){return owner},owned(){return true},
              read(captured,id,present){reads.push([captured,id,present])},flush(){},drop(){},stop(){}};
            vm.runInContext(${JSONObject.quote(script)},context);
            arm(root,root.hass);root.hass.states['light.a'];
            const kept=root.hass,keptStates=kept.states;
            owner=b;arm(root,root.hass);root.hass.states['light.b'];
            assert.equal(kept.states['light.a'],value);assert.equal(keptStates['light.a'],value,'a hass kept from the load before still reads');
            const off={state:'off'};change('light.b',off);
            assert.equal(root.hass.states['light.b'],off);assert.equal(kept.states['light.b'],off);
            assert.deepEqual(reads,[[a,'light.a',true],[b,'light.b',true],[b,'light.b',true]],'one read each, for the load that made it, and none for a hass kept from the load before');
            stop();change('light.b',value);
            assert.equal(root.hass.states['light.b'],value,'a stopped observer leaves hass.states live');
            assert.equal(reads.length,3);
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun anIdlePollDoesNotMakeHomeAssistantBuildItsStates() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example", observerPortName = "observerPort",
            accessOnly = true)
        val (code, output) = Node.run(stdin = """
            $liveStates
            let built=0;const source=Object.getOwnPropertyDescriptor(root.hass,'states').get;
            Object.defineProperty(root.hass,'states',{enumerable:true,configurable:true,get:()=>{built++;return source()}});
            let arm;host.observerPort={bind(fn){arm=fn},owner(){return 'a'},owned(){return true},read(){},flush(){},drop(){},stop(){}};
            vm.runInContext(${JSONObject.quote(script)},context);
            arm(root,root.hass);const before=built;poll();poll();
            assert.equal(built,before,'Home Assistant builds hass.states only when something asks for it');
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    /** Home Assistant 2027.1: built-in cards read one entity at a time from the states hub. */
    private val statesHub = """
        $setup
        class Hub{
          #states=new Map(Object.entries(states));#listeners=new Set();ready=true;
          get states(){return this.#states}
          get(id){return this.#states.get(id)}
          subscribe(listener){this.#listeners.add(listener);return ()=>this.#listeners.delete(listener)}
          subscribeEntities(ids,callback){return this.subscribe((_,change)=>{if([...ids].some(id=>change.changed.has(id)))callback()})}
          listeners(){return [...this.#listeners]}
          change(id,state){this.#states.set(id,state);for(const listener of [...this.#listeners])listener(this.#states,{replace:false,changed:new Map([[id,state]])})}
        }
        const hub=new Hub();
    """.trimIndent()

    @Test fun aCardReadingTheStatesHubIsLearned() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example")
        val (code, output) = Node.run(stdin = """
            $statesHub
            vm.runInContext(${JSONObject.quote(script)},context);
            const got=[];const deliver=request('entityStatesHub',value=>got.push(value));
            hub.ready=false;deliver(hub);assert.equal(got[0].get('sensor.early'),undefined);hub.ready=true;
            deliver(hub);assert.equal(got[0],got[1],'one hub keeps one identity, so consumers do not subscribe again');
            const [seen]=got;
            assert.equal(seen.ready,true);assert.equal(seen.states instanceof Map,true);assert.equal(seen.states.size,2);
            assert.equal(seen.states,seen.states);
            assert.equal(seen.get('light.a'),value);assert.equal(seen.states.get('light.b'),states['light.b']);
            assert.equal(seen.get('sensor.gone'),undefined);assert.equal(seen.states.has('sensor.lost'),false);
            let changed=0;const unsubscribe=seen.subscribeEntities(['light.a'],()=>changed++);
            const off={state:'off'};hub.change('light.a',off);assert.equal(changed,1);
            assert.equal(seen.get('light.a'),off);
            unsubscribe();hub.change('light.a',value);assert.equal(changed,1);
            flush();
            assert.deepEqual(JSON.parse(messages[0]).payload,{accessed:{'light.a':2,'light.b':1},missing:['sensor.gone','sensor.lost']},
              'a read before the states have loaded is not a missing entity');
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun aCardThatLooksThroughEveryEntityInTheHubIsNotLearnedAsUsingThemAll() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example")
        val (code, output) = Node.run(stdin = """
            $statesHub
            vm.runInContext(${JSONObject.quote(script)},context);
            let seen;request('entityStatesHub',value=>{seen=value})(hub);
            const ids=[];for(const id of seen.states.keys())ids.push(seen.states.get(id)&&id);
            assert.deepEqual(ids,['light.a','light.b']);
            for(const run of microtasks.splice(0))run();
            let went=0;seen.states.forEach((state,id)=>went+=state===states[id]);for(const state of seen.states.values())went+=!!state;
            assert.equal(went+[...seen.states].length,6);
            let heard;seen.subscribe((_,change)=>{for(const id of change.changed.keys())heard=seen.states.get(id)});
            const off={state:'off'};hub.change('light.b',off);assert.equal(heard,off);
            for(const run of microtasks.splice(0))run();
            flush();assert.deepEqual(messages,[]);
            seen.get('light.b');flush();assert.equal(messages.length,1,'a card asking for one entity afterwards still counts');
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun anEntityAskedForWithHasOwnPropertyIsLearned() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example")
        val (code, output) = Node.run(stdin = """
            $setup
            vm.runInContext(${JSONObject.quote(script)},context);poll();
            const own=id=>Object.prototype.hasOwnProperty.call(root.hass.states,id);
            assert.equal(own('sensor.gone'),false);assert.equal(own('light.a'),true);
            assert.deepEqual({...root.hass.states},states);
            flush();
            assert.deepEqual(JSON.parse(messages[0]).payload,{accessed:{'light.a':1},missing:['sensor.gone']});
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun lookingThroughTheHubHidesNoOtherRead() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example")
        val (code, output) = Node.run(stdin = """
            $statesHub
            vm.runInContext(${JSONObject.quote(script)},context);poll();
            let seen;request('entityStatesHub',value=>{seen=value})(hub);
            const reads=()=>{for(const run of microtasks.splice(0))run();flush();return messages.length?JSON.parse(messages.pop()).payload:null};
            assert.deepEqual([...seen.states.keys()],['light.a','light.b']);
            assert.equal(root.hass.states['sensor.missing'],undefined);assert.equal(seen.get('sensor.another'),undefined);
            assert.equal(seen.get('light.a'),value);
            assert.deepEqual(reads(),{accessed:{'light.a':1},missing:['sensor.missing','sensor.another']},'reads after a list was made count');
            // How the frontend finds the lights of a home: a list of every id, then a look at each, for each filter.
            const ids=[...seen.states.keys()];for(let filter=0;filter<2;filter++)for(const id of ids)seen.states.get(id);
            assert.equal(reads(),null,'asking for every entity in turn uses none in particular');
            for(const id of seen.states.keys())seen.get(id);
            seen.get('light.a');seen.get('sensor.another');
            assert.deepEqual(reads(),{accessed:{'light.a':1},missing:['sensor.another']},'a card that asks for one of them in the same task still counts');
            for(const id of seen.states.keys()){assert.equal(id,'light.a');break}
            seen.states.has('light.a');
            assert.deepEqual(reads(),{accessed:{'light.a':1},missing:[]},'a look that stopped early is no look at every entity');
            seen.subscribe((now,change)=>{for(const id of change.changed.keys())now.get(id);now.get('light.a')});
            hub.change('light.b',{state:'on'});
            assert.deepEqual(reads(),{accessed:{'light.a':1},missing:[]},'a listener is recorded for what it asks for by name');
            seen.subscribe((now,change)=>{for(const id of change.changed.keys())now.get(id)});
            hub.change('light.a',value);
            assert.deepEqual(reads(),{accessed:{'light.a':1},missing:[]},'also when that is the only one that changed, whatever other listeners read');
            seen.subscribe((now,change)=>{for(const id of change.changed.keys())now.get(id);now.get('light.b')});
            for(const listener of hub.listeners())listener(hub.states,{replace:false,changed:new Map(hub.states)});
            assert.deepEqual(reads(),{accessed:{'light.a':1,'light.b':1},missing:[]},'and when all of them changed at once');
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun oneCallbackForBothContextsGetsEachValueInItsOwnShape() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example")
        val (code, output) = Node.run(stdin = """
            $statesHub
            vm.runInContext(${JSONObject.quote(script)},context);
            const got=[],both=value=>got.push(value);
            request('states',both)(states);request('entityStatesHub',both)(hub);
            assert.equal(got[0]['light.a'],value);assert.equal(got[1].get('light.a'),value);assert.equal(got[1].states.size,2);
        """.trimIndent())
        assertEquals(output, 0, code)
    }

    @Test fun oneCardsLookThroughTheHubHidesNoOtherCard() {
        Node.assumeAvailable()
        val script = EntityLearningProtocol.documentStartScript("https://ha.example")
        val (code, output) = Node.run(stdin = """
            $statesHub
            vm.runInContext(${JSONObject.quote(script)},context);
            // A filtered panel receives only what its cards use, so together the cards read everything there is.
            const cards=[0,1,2].map(()=>{let hub;return [request('entityStatesHub',value=>{hub=value}),()=>hub]});
            for(const [deliver] of cards)deliver(hub);
            const [lister,first,second]=cards.map(([,seen])=>seen());
            assert.equal([...lister.states.keys()].length,2);first.get('light.a');second.get('light.b');
            for(const run of microtasks.splice(0))run();
            flush();assert.deepEqual(JSON.parse(messages.pop()).payload.accessed,{'light.a':1,'light.b':1});
            assert.equal([...first.states.values()].length,2);first.get('light.a');first.get('light.b');
            for(const run of microtasks.splice(0))run();
            flush();assert.deepEqual(JSON.parse(messages.pop()).payload.accessed,{'light.a':1,'light.b':1},
              'going through the states needs no look by name, so one is a use');
        """.trimIndent())
        assertEquals(output, 0, code)
    }
}
