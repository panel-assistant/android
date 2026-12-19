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
}
