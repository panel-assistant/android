package io.panelassistant.android.gecko

import io.panelassistant.android.pageMicrophoneMuteJs
import io.panelassistant.android.testsupport.Node
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GeckoBridgeStateTest {
    @Test fun aReplacedTopDocumentAnswersWhatItWasAskedWithNull() {
        val questions = TopDocumentQuestions<String>()
        val answers = mutableListOf<String?>()
        val sent = mutableListOf<Pair<String, Int>>()
        questions.ask({ answers += it }) { port, id -> sent += port to id }
        assertEquals("no document: answered at once", listOf<String?>(null), answers)

        questions.attach("first")
        questions.ask({ answers += "theme:$it" }) { port, id -> sent += port to id }
        questions.attach("first")
        assertEquals("the same document saying hello again loses nothing", 1, answers.size)

        questions.attach("second")
        assertEquals("the new document's hello releases the caller", listOf(null, "theme:null"), answers)
        questions.answer("first", sent.single().second, "\"late\"")
        assertEquals("a late answer from the old document is ignored", 2, answers.size)

        questions.ask({ answers += it }) { port, id -> sent += port to id }
        questions.lost("first")
        assertEquals("losing an old port drops nothing", 2, answers.size)
        questions.answer("second", sent.last().second, "1")
        assertEquals("1", answers.last())

        questions.ask({ answers += "gone:$it" }) { _, _ -> }
        questions.lost("second")
        assertEquals("gone:null", answers.last())
    }

    @Test fun aFailedInstallReleasesEveryWaiterAndTheNextCallerTriesAgain() {
        val bridge = MadeOnce<String>()
        val heard = mutableListOf<String?>()
        assertTrue("the first caller starts the install", bridge.await { heard += it })
        assertFalse("a second waits on the same attempt", bridge.await { heard += it })
        bridge.finished(null)
        assertEquals("both released with no bridge", listOf<String?>(null, null), heard)

        assertTrue("the next caller starts a fresh attempt", bridge.await { heard += it })
        bridge.finished("bridge")
        assertEquals("bridge", heard.last())
        assertFalse("once made it is handed over at once", bridge.await { heard += it })
        assertEquals(4, heard.size)
    }

    /**
     * A reload starts a document under the set registered earlier, which carries the mute of that moment.
     * The surface tells each document the mute as it is now through the evaluator; this runs that message
     * through the real prelude and the real page script against a track the page already holds.
     */
    @Test fun aDocumentStartedWithAStaleMuteIsSilencedByTheSurfacesCorrection() {
        Node.assumeAvailable()
        val prelude = File("src/gecko/assets/panel-gecko/prelude.js").readText()
            .replace("__SET__", "\"set\"").replace("__LISTENERS__", "{}")
            .replace("__MUTED__", "false").replace("__ORIGINS__", "[\"https://ha.example\"]")
        val pageMedia = File("src/main/assets/page-media.js").readText()
        val harness =
            """
            global.window=globalThis;
            global.location={origin:'https://ha.example'};
            const sent=[];
            window.__panelGeckoBridge={postMessage(line){sent.push(JSON.parse(line));},onmessage:null};
            class Track{constructor(){this.kind='audio';this.readyState='live';this._on=true;}
              get enabled(){return this._on;} set enabled(v){this._on=!!v;} clone(){return new Track();}}
            class Stream{constructor(t){this.t=t;} getAudioTracks(){return this.t;} clone(){return new Stream(this.t.map(x=>x.clone()));}}
            const track=new Track();
            class Devices{getUserMedia(){return Promise.resolve(new Stream([track]));}}
            window.MediaDevices=Devices; window.MediaStreamTrack=Track; window.MediaStream=Stream;
            $prelude
            $pageMedia
            const expect=(actual,want,label)=>{if(actual!==want)throw Error(label+': got '+actual+', want '+want);};
            const app=(id,src)=>window.__panelGeckoBridge.onmessage({data:JSON.stringify({e:id,src})});
            (async()=>{
              expect(window.__panelMicrophone.muted(),false,'the document started with the stale mute');
              await new Devices().getUserMedia({audio:true});
              expect(track._on,true,'the page holds a speaking track');
              app(1,${org.json.JSONObject.quote(pageMicrophoneMuteJs(true))});
              expect(track._on,false,'the correction silences the track');
              expect(track.enabled,true,'the page still sees its own setting');
              app(2,${org.json.JSONObject.quote(pageMicrophoneMuteJs(false))});
              expect(track._on,true,'and an unmute lets it speak again');
              expect(sent.filter(m=>m.x!==undefined).length,2,'each correction was answered');
            })().catch(error=>{console.error(error.message);process.exit(1);});
            """.trimIndent()
        val (code, output) = Node.run(stdin = harness)
        assertEquals(output, 0, code)
    }

    private class Registrar {
        val asked = mutableListOf<String>()
        private val answers = mutableListOf<(String?) -> Unit>()
        var next = 0
        val commits = ScriptSetCommits({ "set-${++next}" }, { set, done -> asked += set; answers += done }, { failures += it })
        val failures = mutableListOf<String>()
        fun answer(index: Int, error: String? = null) = answers[index](error)
    }

    @Test fun aRegistrationThatFailsStartsNoLoadAndTheRetryRegistersAgain() {
        val registrar = Registrar()
        val commits = registrar.commits
        val ran = mutableListOf<String>()
        commits.run(load = { ran += "sign-in page" })
        commits.run(dropped = { ran += "denied" }) { ran += "page navigation" }
        assertEquals("one registration for both", listOf("set-1"), registrar.asked)

        registrar.answer(0, "the dashboard bridge is unavailable")
        assertEquals("no page started without its scripts; the owed answer was given", listOf("denied"), ran)
        assertEquals("the owner hears it once", listOf("the dashboard bridge is unavailable"), registrar.failures)
        assertFalse(commits.settled)

        commits.run(load = { ran += "retry" })
        assertEquals("the retry registers afresh", listOf("set-1", "set-2"), registrar.asked)
        registrar.answer(1)
        assertEquals(listOf("denied", "retry"), ran)
        assertTrue(commits.settled)
        assertEquals("set-2", commits.committed)
        commits.run(load = { ran += "next" })
        assertEquals("a settled set needs no registration", 2, registrar.asked.size)
    }

    @Test fun aSetChangedWhileRegisteringIsRegisteredAgainBeforeAnyLoad() {
        val registrar = Registrar()
        val commits = registrar.commits
        val ran = mutableListOf<String>()
        commits.run(load = { ran += "load" })
        commits.changed()
        registrar.answer(0)
        assertEquals("the load waits for the changed set", emptyList<String>(), ran)
        assertEquals(listOf("set-1", "set-2"), registrar.asked)
        registrar.answer(0)
        assertEquals("a late answer for the old set changes nothing", emptyList<String>(), ran)
        registrar.answer(1)
        assertEquals(listOf("load"), ran)

        commits.lost()
        commits.run(load = { ran += "after restart" })
        assertEquals("a restarted bridge is registered with again", 3, registrar.asked.size)
        registrar.answer(1)
        assertEquals("the lost registration's answer is ignored", listOf("load"), ran)
        registrar.answer(2)
        assertEquals(listOf("load", "after restart"), ran)
    }

    /** The bridge's background page, with a registration still running when its port goes away. */
    @Test fun aRequestAnsweredOnADeadPortDoesNotStopTheRequestsAfterIt() {
        Node.assumeAvailable()
        val background = File("src/gecko/assets/panel-gecko/background.js").readText()
        val harness =
            """
            const ports=[]; let release;
            const makePort=()=>{const port={dead:false,acks:[],listeners:[],
              onMessage:{addListener(f){port.listeners.push(f);}},onDisconnect:{addListener(f){port.gone=f;}},
              postMessage(m){if(port.dead)throw Error('disconnected port');port.acks.push(m);}};ports.push(port);return port;};
            let registrations=0;
            global.browser={runtime:{connectNative:makePort},contentScripts:{register(){registrations++;
              return registrations===1?new Promise(done=>{release=()=>done({unregister(){return Promise.resolve();}});})
                :Promise.resolve({unregister(){return Promise.resolve();}});}}};
            global.setTimeout=(f)=>f();
            $background
            const tick=()=>new Promise(done=>setImmediate(done));
            (async()=>{
              const first=ports[0];
              first.listeners[0]({op:'register',surface:'a',set:'one',matches:['https://ha.example/*'],codes:['1']});
              await tick();
              first.dead=true; first.gone();
              const second=ports[1];
              if(!second)throw Error('no reconnect');
              release();
              second.listeners[0]({op:'register',surface:'a',set:'two',matches:['https://ha.example/*'],codes:['1']});
              for(let i=0;i<5;i++)await tick();
              if(registrations!==2)throw Error('registrations: '+registrations);
              if(second.acks.length!==1||second.acks[0].set!=='two')throw Error('second port acks: '+JSON.stringify(second.acks));
            })().catch(error=>{console.error(error.message);process.exit(1);});
            """.trimIndent()
        val (code, output) = Node.run(stdin = harness)
        assertEquals(output, 0, code)
    }
}
