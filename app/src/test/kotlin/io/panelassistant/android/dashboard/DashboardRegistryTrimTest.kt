package io.panelassistant.android.dashboard

import io.panelassistant.android.ExternalAuthProtocol
import io.panelassistant.android.testsupport.Node
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The registry results a filtered dashboard hands Home Assistant's frontend, run through the scripts the
 * built-in renderer installs, in the order it installs them, under a model of the frontend.
 *
 * The model is what frontend 20260930.3 does with them (connection-mixin, ws-device_registry and
 * home-assistant-js-websocket): it sends `config/entity_registry/list_for_display`,
 * `config/device_registry/list` and `config/area_registry/list` on connect, Home Assistant answers them in
 * one batched array frame among other messages, the device list is fetched again on every
 * `device_registry_updated`, and a child device takes its manufacturer from its parent in the same list
 * and its area when it has none. What the owner sees is what the frontend holds: names, devices and areas.
 * A dashboard resource's own `state_changed` subscription (lovelace-header-cards subscribes at module load)
 * is modelled by `subscribeStateEvents`, which records the entity of every event its callback is handed.
 */
class DashboardRegistryTrimTest {

    private val haUrl = "https://ha.example"
    private val allowed = listOf("light.kitchen", "sensor.hall_temperature")

    /** Scripts as `createDashboardWebView` installs them with the filter on and a forcing theme. */
    private fun installed(filter: Boolean = true): List<String> = listOfNotNull(
        ExternalAuthProtocol.dashboardThemePolicyJs(false),
        if (filter) EntityFilterProtocol.documentStartScript(haUrl, allowed) else null,
        EntityLearningProtocol.documentStartScript(haUrl, setOf(haUrl), featureCostsEnabled = true),
        ExternalAuthProtocol.dashboardThemeSocketJs(false, haUrl, setOf(haUrl)),
    )

    private fun page(scenario: String, scripts: List<String> = installed()): String {
        Node.assumeAvailable()
        val harness = """
            const store=new Map();
            globalThis.localStorage={getItem:k=>store.has(k)?store.get(k):null,setItem:(k,v)=>store.set(k,String(v)),removeItem:k=>store.delete(k)};
            globalThis.window=globalThis;window.top=window;
            globalThis.location={href:'$haUrl/lovelace/0'};
            globalThis.matchMedia=q=>({media:String(q),matches:false});
            globalThis.document={querySelector(){return null}};
            globalThis.setInterval=()=>0;
            class Native extends EventTarget{
              constructor(url){super();this.url=String(url);this.wire=[];this.readyState=1;}
              send(data){this.wire.push(data);}
              serve(data){this.dispatchEvent(new MessageEvent('message',{data}));}
            }
            Native.CONNECTING=0;Native.OPEN=1;Native.CLOSING=2;Native.CLOSED=3;
            globalThis.WebSocket=Native;
            ${scripts.joinToString("\n")}
            // --- the frontend -------------------------------------------------------------------------
            const socket=new WebSocket('wss://ha.example/api/websocket');
            const delivered=[],pending=new Map(),events=new Map();let nextId=1;
            const hass={entities:{},devices:{},areas:{}};
            socket.addEventListener('message',ev=>{
              delivered.push(ev.data);
              let frames;try{frames=JSON.parse(ev.data)}catch(e){return}
              if(!Array.isArray(frames))frames=[frames];
              for(const f of frames){const cb=pending.get(f.id);if(cb&&f.type==='result'){pending.delete(f.id);if(f.success)cb(f.result)}
                const listener=events.get(f.id);if(listener&&f.type==='event')listener(f.event)}
            });
            function request(type,cb){const id=nextId++;pending.set(id,cb);socket.send(JSON.stringify({type,id}));return id}
            const entityRequest=()=>request('config/entity_registry/list_for_display',r=>{
              hass.entities={};for(const e of r.entities||[])hass.entities[e.ei]={entity_id:e.ei,name:e.en,device_id:e.di,area_id:e.ai}});
            const deviceRequest=()=>request('config/device_registry/list',rows=>{
              const parents=new Map(rows.filter(d=>'connections' in d).map(d=>[d.id,d]));hass.devices={};
              for(const d of rows){const p=parents.get(d.parent_device_id);
                hass.devices[d.id]='connections' in d?d:{manufacturer:p?p.manufacturer:null,...d}}});
            const areaRequest=()=>request('config/area_registry/list',rows=>{hass.areas={};for(const a of rows)hass.areas[a.area_id]=a});
            const subId=nextId++;socket.send(JSON.stringify({type:'subscribe_entities',id:subId}));
            // ws-device_registry: every device_registry_updated refetches the whole device list.
            const subscribeDeviceEvents=()=>{const id=nextId++;events.set(id,()=>deviceRequest());socket.send(JSON.stringify({type:'subscribe_events',event_type:'device_registry_updated',id}))};
            const seen=[];
            const subscribeEvents=(eventType,cb)=>{const id=nextId++;events.set(id,cb);socket.send(JSON.stringify({type:'subscribe_events',event_type:eventType,id}));return id};
            const subscribeStateEvents=()=>subscribeEvents('state_changed',e=>seen.push(e.data&&e.data.entity_id));
            const stateChanged=(id,entityId)=>JSON.stringify({id,type:'event',event:{event_type:'state_changed',data:{entity_id:entityId,old_state:null,new_state:{entity_id:entityId,state:'on',attributes:{}}}}});
            const lastRequest=type=>socket.wire.map(w=>JSON.parse(w)).filter(m=>m.type===type).pop().id;
            const serve=frame=>socket.serve(typeof frame==='string'?frame:JSON.stringify(frame));
            const result=(id,value)=>({id,type:'result',success:true,result:value});
            // What the user sees for an entity: its name, its device's maker and its area's name.
            function shown(entityId){
              const e=hass.entities[entityId];if(!e)return entityId;
              const d=e.device_id&&hass.devices[e.device_id];
              const p=d&&d.parent_device_id&&hass.devices[d.parent_device_id];
              const areaId=e.area_id||(d&&(d.area_id||(p&&p.area_id)));
              const a=areaId&&hass.areas[areaId];
              return [e.name,d?d.manufacturer:'-',a?a.name:'-'].join('/');
            }
            const ENTITIES={entity_categories:{'0':'config','1':'diagnostic'},entities:[
              {ei:'light.kitchen',en:'Kitchen light',di:'dev_kitchen',ec:0},
              {ei:'sensor.hall_temperature',en:'Hall temperature',di:'dev_hall_child'},
              {ei:'switch.garage',en:'Garage',di:'dev_garage'},
              {ei:'sensor.loft',en:'Loft',ai:'loft'}]};
            const DEVICES=[
              {id:'dev_kitchen',name:'Kitchen bulb',manufacturer:'Hue',area_id:'kitchen',connections:[]},
              {id:'dev_hall_child',name:'Hall sensor',parent_device_id:'dev_hub',area_id:null},
              {id:'dev_hub',name:'Hub',manufacturer:'Aqara',area_id:'hall',connections:[]},
              {id:'dev_garage',name:'Garage relay',manufacturer:'Shelly',area_id:'garage',connections:[]}];
            const AREAS=[{area_id:'kitchen',name:'Kitchen'},{area_id:'hall',name:'Hall'},{area_id:'garage',name:'Garage'},{area_id:'loft',name:'Loft'}];
            const STATE_EVENT=JSON.stringify({id:subId,type:'event',event:{a:{'light.kitchen':{s:'on',a:{}}}}});
            $scenario
        """.trimIndent()
        val (code, out) = Node.run(stdin = harness)
        assertEquals("page run failed:\n$out", 0, code)
        return out.trim()
    }

    /** The connect batch exactly as Home Assistant coalesces it: a state event among the three results. */
    private val connectBatch = """
        subscribeDeviceEvents();const e=entityRequest(),d=deviceRequest(),a=areaRequest();
        serve('['+STATE_EVENT+','+[result(e,ENTITIES),result(d,DEVICES),result(a,AREAS)].map(m=>JSON.stringify(m)).join(',')+']');
    """.trimIndent()

    @Test fun aBatchedConnectFrameHandsTheFrontendOnlyTheAllowedEntitiesAndTheirDevices() {
        val out = page(
            """
            $connectBatch
            console.log(JSON.stringify([Object.keys(hass.entities),Object.keys(hass.devices).sort(),Object.keys(hass.areas).length]));
            """.trimIndent(),
        )
        assertEquals(
            """[["light.kitchen","sensor.hall_temperature"],["dev_hall_child","dev_hub","dev_kitchen"],4]""",
            out,
        )
    }

    @Test fun everyAllowedEntityShowsTheSameNameMakerAndAreaAsUntrimmed() {
        val show = "$connectBatch console.log(JSON.stringify(['light.kitchen','sensor.hall_temperature'].map(shown)));"
        val trimmed = page(show)
        assertEquals("""["Kitchen light/Hue/Kitchen","Hall temperature/Aqara/Hall"]""", trimmed)
        assertEquals(page(show, installed(filter = false)), trimmed)
    }

    @Test fun otherMessagesInTheBatchArriveUnchanged() {
        val out = page(
            """
            $connectBatch
            const frames=JSON.parse(delivered[0]);
            console.log(JSON.stringify([delivered.length,JSON.stringify(frames[0])===STATE_EVENT,JSON.stringify(frames[3].result)===JSON.stringify(AREAS),JSON.stringify(frames[1].result.entity_categories)]));
            """.trimIndent(),
        )
        assertEquals("""[1,true,true,"{\"0\":\"config\",\"1\":\"diagnostic\"}"]""", out)
    }

    @Test fun aFrameWithoutARegistryResultArrivesByteForByteWhileOneIsPending() {
        // Home Assistant writes 21.0 where JSON.stringify would write 21: a frame it has nothing to trim
        // in must not be re-encoded.
        val out = page(
            """
            entityRequest();
            const frame='[{"id":'+subId+',"type":"event","event":{"c":{"sensor.hall_temperature":{"+":{"s":"21.0","a":{"t":21.0}}}}}}]';
            serve(frame);
            console.log(JSON.stringify([delivered[0]===frame]));
            """.trimIndent(),
        )
        assertEquals("[true]", out)
    }

    @Test fun anEntityMovedToADeviceTheLastDeviceListWithheldGetsThatDevice() {
        // Home Assistant answers the frontend's two refetches independently: here the device list (with the
        // kitchen light's new device) lands first, then the entity registry that moves the light onto it.
        val out = page(
            """
            $connectBatch
            const moved=[...DEVICES,{id:'dev_kitchen_new',name:'Kitchen bulb v2',manufacturer:'IKEA',area_id:'kitchen',connections:[]}];
            const d2=deviceRequest();serve(result(d2,moved));
            const e2=entityRequest();
            serve(result(e2,{...ENTITIES,entities:ENTITIES.entities.map(r=>r.ei==='light.kitchen'?{...r,di:'dev_kitchen_new'}:r)}));
            setTimeout(()=>{
              serve(result(lastRequest('config/device_registry/list'),moved));
              console.log(JSON.stringify([shown('light.kitchen'),Object.keys(hass.devices).sort()]));
            },20);
            """.trimIndent(),
        )
        assertEquals(
            """["Kitchen light/IKEA/Kitchen",["dev_hall_child","dev_hub","dev_kitchen_new"]]""",
            out,
        )
    }

    @Test fun anEntityRefreshThatReachesNoWithheldDeviceCausesNoDeviceRefetch() {
        val out = page(
            """
            $connectBatch
            const before=socket.wire.length;const e2=entityRequest();serve(result(e2,ENTITIES));
            setTimeout(()=>console.log(JSON.stringify(socket.wire.slice(before).map(w=>JSON.parse(w).type))),20);
            """.trimIndent(),
        )
        assertEquals("""["config/entity_registry/list_for_display"]""", out)
    }

    @Test fun withoutTheFrontendsDeviceSubscriptionDevicesArriveWhole() {
        // Nothing could tell the frontend to refetch a withheld device, so none is withheld.
        val out = page(
            """
            const e=entityRequest(),d=deviceRequest();
            serve('['+[result(e,ENTITIES),result(d,DEVICES)].map(m=>JSON.stringify(m)).join(',')+']');
            console.log(JSON.stringify([Object.keys(hass.entities).length,Object.keys(hass.devices).length]));
            """.trimIndent(),
        )
        assertEquals("[2,4]", out)
    }

    @Test fun aDeviceRefetchInItsOwnFrameIsTrimmedToo() {
        val out = page(
            """
            $connectBatch
            const again=deviceRequest();serve(result(again,DEVICES));
            console.log(JSON.stringify(JSON.parse(delivered[1]).result.map(d=>d.id).sort()));
            """.trimIndent(),
        )
        assertEquals("""["dev_hall_child","dev_hub","dev_kitchen"]""", out)
    }

    @Test fun withoutTheFilterNothingIsTrimmed() {
        val out = page(
            "$connectBatch console.log(JSON.stringify([Object.keys(hass.entities).length,Object.keys(hass.devices).length]));",
            installed(filter = false),
        )
        assertEquals("[4,4]", out)
    }

    @Test fun devicesBeforeAnyEntityRegistryArriveWhole() {
        // Nothing yet says which devices the allowed entities reach, so keeping all is the safe answer.
        val out = page(
            "subscribeDeviceEvents();const d=deviceRequest();serve(result(d,DEVICES));console.log(Object.keys(hass.devices).length);",
        )
        assertEquals("4", out)
    }

    @Test fun anUnknownEntityRegistryShapeArrivesByteForByteAndLeavesDevicesWhole() {
        // A renamed row list, or rows keyed other than `ei`, must not read as "no allowed rows".
        val out = page(
            """
            const shapes=[{rows:ENTITIES.entities},{entities:ENTITIES.entities.map(({ei,...r})=>({entity_id:ei,...r}))}];
            subscribeDeviceEvents();
            const served=shapes.map(shape=>{
              const e=entityRequest(),d=deviceRequest();
              const frame=JSON.stringify([{id:e,type:'result',success:true,result:shape},result(d,DEVICES)]);
              serve(frame);return frame;
            });
            console.log(JSON.stringify(delivered.map((f,i)=>f===served[i])));
            """.trimIndent(),
        )
        assertEquals("[true,true]", out)
    }

    @Test fun deviceRowsWithoutAnIdArriveWhole() {
        val out = page(
            """
            $connectBatch
            const again=deviceRequest();const odd=JSON.stringify(result(again,DEVICES.map(({id,...r})=>({device_id:id,...r}))));
            serve(odd);
            console.log(JSON.stringify([delivered[1]===odd]));
            """.trimIndent(),
        )
        assertEquals("[true]", out)
    }

    @Test fun aMalformedFrameWhileARegistryRequestIsPendingArrivesByteForByte() {
        val out = page(
            """
            entityRequest();
            const broken='[{"id":2,"type":"result","success":true,"result":{"entities":[';
            serve(broken);
            console.log(JSON.stringify([delivered[0]===broken]));
            """.trimIndent(),
        )
        assertEquals("[true]", out)
    }

    @Test fun aBinaryFrameWhileARegistryRequestIsPendingArrivesUntouched() {
        val out = page(
            """
            entityRequest();
            const bytes=new Uint8Array([0x5b,0x7b,0x7d,0x5d]).buffer;
            socket.serve(bytes);
            console.log(JSON.stringify([delivered[0]===bytes]));
            """.trimIndent(),
        )
        assertEquals("[true]", out)
    }

    @Test fun aFailedRegistryResultArrivesByteForByte() {
        val out = page(
            """
            const e=entityRequest();
            const failed=JSON.stringify({id:e,type:'result',success:false,error:{code:'unknown_command',message:'x'}});
            serve(failed);
            console.log(JSON.stringify([delivered[0]===failed]));
            """.trimIndent(),
        )
        assertEquals("[true]", out)
    }

    @Test fun aResourcesStateChangedSubscriptionIsHandedOnlyAllowedEntitiesInABatchedFrame() {
        val out = page(
            """
            // The subscription's own result and an event without data stay next to the dropped events.
            const s=subscribeStateEvents();
            const noData=JSON.stringify({id:s,type:'event',event:{event_type:'state_changed'}});
            serve('['+[JSON.stringify(result(s,null)),stateChanged(s,'switch.garage'),stateChanged(s,'light.kitchen'),STATE_EVENT,noData,stateChanged(s,'sensor.loft')].join(',')+']');
            // The allowed entity's event follows in its own frame on the next task.
            setTimeout(()=>{
              const frames=delivered.map(f=>JSON.parse(f).map(JSON.stringify));
              console.log(JSON.stringify([seen,frames.map(f=>f.length),frames[0][0]===JSON.stringify(result(s,null)),frames[0][1]===STATE_EVENT,frames[0][2]===noData,(frames[1]||[])[0]===stateChanged(s,'light.kitchen')]));
            },20);
            """.trimIndent(),
        )
        assertEquals("""[[null,"light.kitchen"],[3,1],true,true,true,true]""", out)
    }

    @Test fun aStateChangedFrameForAnotherEntityReachesNoSubscriberAndTheStreamGoesOn() {
        val out = page(
            """
            const s=subscribeStateEvents();
            serve(stateChanged(s,'switch.garage'));serve(stateChanged(s,'sensor.hall_temperature'));
            console.log(JSON.stringify(seen));
            """.trimIndent(),
        )
        assertEquals("""["sensor.hall_temperature"]""", out)
    }

    @Test fun stateChangedFramesWithNothingToDropArriveUnchanged() {
        // An allowed entity's event (Home Assistant writes 21.0, which a re-encode would turn into 21), another
        // event type's subscription naming an entity, an event that does not say state_changed, and a binary
        // frame all arrive as Home Assistant sent them.
        val out = page(
            """
            const s=subscribeStateEvents(),other=subscribeEvents('call_service',()=>{});
            const frames=[
              '[{"id":'+s+',"type":"event","event":{"event_type":"state_changed","data":{"entity_id":"sensor.hall_temperature","new_state":{"state":"21.0","attributes":{"t":21.0}}}}}]',
              JSON.stringify({id:other,type:'event',event:{event_type:'call_service',data:{entity_id:'switch.garage',note:'state_changed'}}}),
              JSON.stringify({id:s,type:'event',event:{data:{entity_id:'switch.garage'}}}),
              new Uint8Array([0x5b,0x5d]).buffer,
            ];
            frames.forEach(f=>socket.serve(f));
            console.log(JSON.stringify(delivered.map((f,i)=>f===frames[i])));
            """.trimIndent(),
        )
        assertEquals("[true,true,true,true]", out)
    }

    @Test fun aHeaderCardRefreshedByAnAllowedEventShowsTheStateItsFrameCarried() {
        // lovelace-header-cards hands its cards the frontend's published states on each state_changed event.
        // Home Assistant can put an entity's state update and its event in one frame, and the frontend
        // publishes the update a microtask later; the events now dropped used to refresh the cards after it.
        val out = page(
            """
            let published='off',header='off';
            events.set(subId,()=>queueMicrotask(()=>{published='on'}));
            const s=subscribeEvents('state_changed',()=>{header=published});
            serve('['+STATE_EVENT+','+stateChanged(s,'light.kitchen')+']');
            Promise.resolve().then(()=>serve(stateChanged(s,'switch.garage')));
            setTimeout(()=>console.log(JSON.stringify([published,header])),20);
            """.trimIndent(),
        )
        assertEquals("""["on","on"]""", out)
    }

    @Test fun anAllowedEventArrivingWhileOthersWaitIsHandedOnAfterThem() {
        val out = page(
            """
            const order=[];const s=subscribeEvents('state_changed',e=>order.push(e.data.new_state.state));
            const changed=(state)=>({id:s,type:'event',event:{event_type:'state_changed',data:{entity_id:'light.kitchen',new_state:{state}}}});
            serve('['+STATE_EVENT+','+JSON.stringify(changed('first'))+']');serve(changed('second'));
            setTimeout(()=>console.log(JSON.stringify(order)),20);
            """.trimIndent(),
        )
        assertEquals("""["first","second"]""", out)
    }

    @Test fun aHeldEventIsNotHandedOnAfterTheSocketCloses() {
        // After a close the frontend reuses subscription ids on its next socket.
        val out = page(
            """
            const s=subscribeStateEvents();
            serve('['+STATE_EVENT+','+stateChanged(s,'light.kitchen')+']');socket.readyState=3;
            setTimeout(()=>console.log(JSON.stringify([seen,delivered.length])),20);
            """.trimIndent(),
        )
        assertEquals("""[[],1]""", out)
    }

    /** The `entity_ids` the entity registry request went out with, per Home Assistant version in `auth_ok`. */
    private fun sentEntityIds(authOk: String?, scripts: List<String> = installed()): String = page(
        """
        ${if (authOk == null) "" else "serve('$authOk');"}
        const e=entityRequest();
        const sent=socket.wire.map(w=>JSON.parse(w)).find(m=>m.id===e);
        console.log(JSON.stringify(sent.entity_ids===undefined?null:sent.entity_ids));
        """.trimIndent(),
        scripts,
    )

    @Test fun homeAssistant2026_12IsAskedForOnlyTheAllowedEntities() {
        val ids = """["light.kitchen","sensor.hall_temperature"]"""
        assertEquals(ids, sentEntityIds("""{"type":"auth_ok","ha_version":"2026.12.2"}"""))
        assertEquals(ids, sentEntityIds("""{"type":"auth_ok","ha_version":"2027.1.0.dev202612100230"}"""))
    }

    @Test fun earlierHomeAssistantIsAskedForTheWholeRegistry() {
        // Before 2026.12 the command refuses an unknown key, so the trim alone keeps the rows out.
        assertEquals("null", sentEntityIds("""{"type":"auth_ok","ha_version":"2026.11.4"}"""))
        assertEquals("null", sentEntityIds(null))
        assertEquals("null", sentEntityIds("""{"type":"auth_ok","ha_version":"2026.12.2"}""", installed(filter = false)))
    }

    @Test fun aDevelopmentBuildOf2026_12IsAskedForTheWholeRegistry() {
        // Development snapshots of 2026.12 predate the key and refuse the request with it.
        assertEquals("null", sentEntityIds("""{"type":"auth_ok","ha_version":"2026.12.0.dev0"}"""))
        assertEquals("""["light.kitchen","sensor.hall_temperature"]""", sentEntityIds("""{"type":"auth_ok","ha_version":"2026.12.0b1"}"""))
    }

    @Test fun anAllowListWithAnIdOutsideCoresFormatIsAskedUnfiltered() {
        // Core refuses the whole request for one such id, yet registers some (light.kitchen__2 after a
        // collision): dropping it would hide an allowed entity, so the trim alone filters.
        val script = EntityFilterProtocol.documentStartScript(haUrl, listOf("light.kitchen", "light.kitchen__2"))
        val out = sentEntityIds("""{"type":"auth_ok","ha_version":"2026.12.2"}""", listOf(script))
        assertEquals("null", out)
    }

    @Test fun onlyTheHandshakesAuthOkSetsTheVersion() {
        // A state event whose text mentions auth_ok changes nothing about what the server takes.
        val event = """{"id":1,"type":"event","event":{"a":{"sensor.x":{"s":"on","a":{"friendly_name":"auth_ok"}}}}}"""
        assertEquals(
            """["light.kitchen","sensor.hall_temperature"]""",
            page(
                """
                serve('{"type":"auth_ok","ha_version":"2026.12.2"}');
                serve(${'$'}{JSON.stringify(event)});
                const e=entityRequest();
                console.log(JSON.stringify(socket.wire.map(w=>JSON.parse(w)).find(m=>m.id===e).entity_ids));
                """.trimIndent().replace("${'$'}{JSON.stringify(event)}", org.json.JSONObject.quote(event)),
            ),
        )
    }

    @Test fun aServerThatRefusesTheFilterIsAskedWholeOnTheNextConnection() {
        val out = page(
            """
            serve('{"type":"auth_ok","ha_version":"2026.12.2"}');
            const first=entityRequest();
            serve({id:first,type:'result',success:false,error:{code:'invalid_format',message:'extra keys not allowed'}});
            const again=new WebSocket('wss://ha.example/api/websocket');
            again.serve('{"type":"auth_ok","ha_version":"2026.12.2"}');
            again.send(JSON.stringify({type:'config/entity_registry/list_for_display',id:1}));
            console.log(JSON.stringify([socket.wire.map(w=>JSON.parse(w)).find(m=>m.id===first).entity_ids.length,JSON.parse(again.wire[0]).entity_ids===undefined]));
            """.trimIndent(),
        )
        assertEquals("[2,true]", out)
    }

    @Test fun anEmptyAllowListAsksForNoRealEntity() {
        val script = EntityFilterProtocol.documentStartScript(haUrl, emptyList())
        val out = sentEntityIds("""{"type":"auth_ok","ha_version":"2026.12.2"}""", listOf(script))
        assertEquals("""["${EntityFilterProtocol.EMPTY_SUBSCRIPTION_ENTITY_ID}"]""", out)
    }

    @Test fun aServerFilteredResultShowsTheSameAsATrimmedOne() {
        val show = """
            serve('{"type":"auth_ok","ha_version":"2026.12.2"}');
            subscribeDeviceEvents();const e=entityRequest(),d=deviceRequest(),a=areaRequest();
            const sent=socket.wire.map(w=>JSON.parse(w)).find(m=>m.id===e);
            const filtered={...ENTITIES,entities:ENTITIES.entities.filter(r=>sent.entity_ids.includes(r.ei))};
            serve('['+[result(e,filtered),result(d,DEVICES),result(a,AREAS)].map(m=>JSON.stringify(m)).join(',')+']');
            console.log(JSON.stringify(['light.kitchen','sensor.hall_temperature'].map(shown).concat(Object.keys(hass.entities))));
        """.trimIndent()
        assertEquals(
            """["Kitchen light/Hue/Kitchen","Hall temperature/Aqara/Hall","light.kitchen","sensor.hall_temperature"]""",
            page(show),
        )
    }
}
