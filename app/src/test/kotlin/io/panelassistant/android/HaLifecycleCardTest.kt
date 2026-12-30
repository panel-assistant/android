package io.panelassistant.android

import io.panelassistant.android.sensors.HaLifecycle
import io.panelassistant.android.sensors.HaLifecycleNotice
import io.panelassistant.android.sensors.HaLifecyclePhase
import io.panelassistant.android.sensors.HaLifecycleReason
import io.panelassistant.android.sensors.HaLifecycleState
import io.panelassistant.android.testsupport.Node
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The restart card, driven through the lifecycle tracker it reads: Panel Assistant notices arrive, the
 * tracker's own clock advances, and the card's step, track and times come from its snapshot.
 */
class HaLifecycleCardTest {
    private val max = HA_LIFECYCLE_PROGRESS_MAX
    private val saved = mutableListOf<String>()
    private val restart = DashboardRestart(1, "20000,60000,20000", saved::add)

    private fun HaLifecycle.notice(phase: HaLifecyclePhase, nowMs: Long, elapsedMs: Long? = 0L, expectedMs: Long? = 100_000L) =
        onNativeNotice(HaLifecycleNotice(phase, HaLifecycleReason.RESTART, elapsedMs, expectedMs), nowMs)

    private fun cardAt(tracker: HaLifecycle, nowMs: Long, dashboardConnected: Boolean = false): HaLifecycleCard? {
        val snap = tracker.snapshot(nowMs)
        val state = haLifecycleNoticeState(snap, live(dashboardConnected)) ?: return null
        restart.observe(snap, dashboardConnected)
        return haLifecycleCard(state, snap, dashboardConnected, restart = restart)
    }

    @Test fun aMeasuredRestartCountsDownWhileStoppingFillsTheFirstStep() {
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.SHUTTING_DOWN, 0L) }
        val card = cardAt(tracker, 15_000L)!!
        assertEquals(HaRestartStep.STOPPING, card.step)
        assertEquals(85_000L, card.remainingMs)
        assertEquals(100_000L, card.usualMs)
        // Three quarters of this panel’s usual 20 seconds to first response.
        assertEquals(listOf(max * 3 / 4, 0, 0), card.fills)
    }

    @Test fun activeStepAdvancesFromItsOwnStartAndCannotFillTheNextStep() {
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L)
            notice(HaLifecyclePhase.STARTING, 20_000L, elapsedMs = 20_000L)
        }
        assertEquals(listOf(max, max, 0), cardAt(tracker, 90_000L)!!.fills)
        assertEquals(listOf(max, max, 0), cardAt(tracker, 90_000L, true)!!.fills)
        assertEquals(listOf(max, max, max / 4), cardAt(tracker, 95_000L, true)!!.fills)
    }

    @Test fun usableStopsTheClockAndTeachesOnlyTheDashboardTime() {
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.SHUTTING_DOWN, 0L, expectedMs = 355_000) }
        val first = DashboardRestart(1, "", saved::add)
        fun observe(at: Long, connected: Boolean): HaLifecycleCard {
            val snap = tracker.snapshot(at)
            first.observe(snap, connected)
            return haLifecycleCard(snap.state, snap, connected, restart = first)
        }
        assertEquals("Home Assistant's own total stands in", 355_000L, observe(1, true).usualMs)
        assertEquals(HaRestartStep.STOPPING, observe(2, true).step)
        observe(1000, false)
        assertEquals(HaRestartStep.RELOADING, observe(20_000, true).step)
        val starting = HaLifecycleNotice(HaLifecyclePhase.STARTING, HaLifecycleReason.RESTART, 22_000, 355_000, listOf("Vacuum"))
        tracker.onNativeNotice(starting, 22_000)
        first.check(tracker.snapshot(22_000), { it(false) }, { 0L })
        assertEquals(R.string.ha_reloading_detail, haLifecycleDetail(observe(22_000, true)))
        var stale: ((Boolean) -> Unit)? = null
        first.check(tracker.snapshot(23_000), { stale = it }, { 0L })
        observe(24_000, false)
        observe(25_000, true)
        stale!!(true)
        assertTrue(saved.isEmpty())
        first.check(tracker.snapshot(27_000), { it(true) }, { 0L })
        val usable = observe(320_000, true)
        assertEquals(R.string.ha_dashboard_ready, haLifecycleDetail(usable))
        assertEquals(listOf("Vacuum"), usable.startingIntegrations)
        assertNull(usable.overdueMs)
        assertEquals(listOf(max, max, max), usable.fills)
        first.check(tracker.snapshot(320_000), { it(true) }, { 0L })
        assertEquals("20000,0,7000", saved.single())
        val next = DashboardRestart(2, saved.single())
        assertEquals(27_000L, haLifecycleCard(HaLifecycleState.SHUTTING_DOWN, tracker.snapshot(1), restart = next).usualMs)
    }

    @Test fun aPanelWithoutItsOwnTimesBorrowsAndNeverKeepsTheLoan() {
        val total = HaLifecycleNotice(HaLifecyclePhase.SHUTTING_DOWN, HaLifecycleReason.CORE_UPDATE, 0L, 90_001L)
        val panels = total.copy(usualPhasesMs = listOf(20_000L, 40_000L, 10_000L))
        fun show(notice: HaLifecycleNotice, history: String, at: Long) = HaLifecycle().apply { onNativeNotice(notice, 0L) }.snapshot(at)
            .let { haLifecycleCard(it.state, it, restart = DashboardRestart(it.episode, history)) }
        assertEquals("its own first", 6_000L, show(panels, "1000,2000,3000", 0L).usualMs)
        val borrowed = show(panels, "", 10_000L)
        assertEquals(70_000L, borrowed.usualMs)
        assertEquals(60_000L, borrowed.remainingMs)
        assertEquals(listOf(max / 2, 0, 0), borrowed.fills)
        assertEquals("the track is drawn to the times the card counts with", listOf(20_000L, 40_000L, 10_000L), borrowed.durations)
        val last = show(total, "", 15_000L)
        assertEquals(90_001L, last.usualMs)
        assertEquals("three equal steps", listOf(30_000L, 30_000L, 30_001L), last.durations)
        assertEquals(listOf(max / 2, 0, 0), last.fills)

        val tracker = HaLifecycle().apply { onNativeNotice(panels, 0L) }
        val first = DashboardRestart(1, "", saved::add)
        first.observe(tracker.snapshot(1_000L), false)
        tracker.onNativeNotice(HaLifecycleNotice(HaLifecyclePhase.STARTING, HaLifecycleReason.CORE_UPDATE, 5_000L, null), 5_000L)
        assertEquals("a notice from before the other panels are back takes nothing away", panels.usualPhasesMs, tracker.snapshot(5_000L).usualPhasesMs)
        first.observe(tracker.snapshot(30_000L), true)
        first.check(tracker.snapshot(34_000L), { it(true) }, { 0L })
        assertEquals("only what this panel measured", "5000,25000,4000", saved.single())
        assertEquals("and that wins from then on", 34_000L, show(panels, saved.single(), 0L).usualMs)
    }

    @Test fun aDashboardIsReadyWithoutAnEntityThatHadNoValueBeforeTheRestart() {
        Node.assumeAvailable()
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.SHUTTING_DOWN, 0L) }
        cardAt(tracker, 1, true)
        val captures = mutableListOf<String>()
        restart.observe(tracker.snapshot(100), false, captures::add)
        cardAt(tracker, 200, true)
        val probe = restart.probe()
        restart.observe(tracker.snapshot(300), false, captures::add)
        cardAt(tracker, 400, true)
        val second = restart.probe()
        // This one never saw the server that stopped, so it cannot tell a disabled entity from a late one.
        val joined = DashboardRestart(1, "").apply { observe(HaLifecycle().apply { notice(HaLifecyclePhase.STARTING, 0L) }.snapshot(0), true) }
        joined.observe(tracker.snapshot(100), false, captures::add)
        joined.observe(tracker.snapshot(200), true)
        // This one first heard of the restart after its connection dropped, from a server that was still loading.
        val starting = HaLifecycle().apply { notice(HaLifecyclePhase.STARTING, 0L) }
        val partial = DashboardRestart(1, "")
        partial.observe(starting.snapshot(100), false, captures::add)
        partial.observe(starting.snapshot(200), true)
        val (code, output) = Node.run(stdin = """
            const assert = require('node:assert/strict');
            let root;
            const document = {querySelector: key => key === 'hui-root' ? root : {shadowRoot:document}};
            const open = (...entities) => { root = {hass:{connected:true, states:{'light.room':{state:'on', last_updated:'A'},
                'light.late':{state:'on', last_updated:'A'}}}, _curView:0, lovelace:{config:{views:[{cards:[{entities}]}]}}}; };
            const drop = arm => { root.hass.connected = false; arm(); root.hass = {connected:true, states:{}}; };
            const set = (id, last_updated) => { root.hass.states[id] = {state:'on', last_updated}; };
            const first = () => ${captures[0]}, again = () => ${captures[1]}, late = () => ${captures[2]},
                partial = () => ${captures[3]};
            open('light.room', 'light.late', 'sensor.disabled');
            drop(first);
            set('light.room', 'B');
            console.log($probe); // The late light had a value, so the dashboard waits for it.
            set('light.late', 'B');
            console.log($probe);
            // A second drop shows only what had loaded by then. The late light is still waited for.
            open('light.room', 'light.late', 'sensor.disabled');
            drop(first); set('light.room', 'B'); drop(again); set('light.room', 'C');
            assert.equal($second, false);
            set('light.room', 'D');
            assert.equal($second, false);
            set('light.late', 'D');
            assert.equal($second, false);
            set('light.late', 'E');
            assert.equal($second, true);
            // Nothing on this view can show that the dashboard is back.
            open('sensor.disabled');
            drop(first);
            assert.equal($probe, false);
            open('light.room', 'sensor.disabled');
            drop(late); set('light.room', 'B');
            assert.equal(${joined.probe()}, false);
            set('light.room', 'C');
            assert.equal(${joined.probe()}, false);
            open('light.room', 'light.late');
            delete root.hass.states['light.late'];
            drop(partial); set('light.room', 'B');
            assert.equal(${partial.probe()}, false);
        """.trimIndent())
        assertEquals(output, 0, code)
        val (waiting, ready) = output.trim().lines().map { it.toBooleanStrict() }
        restart.check(tracker.snapshot(400), { it(waiting) }, { 400L })
        assertEquals(false, cardAt(tracker, 400, true)!!.usable)
        restart.check(tracker.snapshot(500), { it(ready) }, { 500L })
        assertTrue(cardAt(tracker, 500, true)!!.usable)
        assertEquals("the panel learns its own time", "20000,60000,20000;200,0,300", saved.single())
    }

    @Test fun aLastUpdateDuringShutdownIsStillCachedOnReconnect() {
        Node.assumeAvailable()
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.SHUTTING_DOWN, 0L) }
        cardAt(tracker, 1, true)
        val initial = restart.probe()
        val captures = mutableListOf<String>()
        restart.observe(tracker.snapshot(100), false, captures::add)
        restart.observe(tracker.snapshot(150), false, captures::add)
        val drop = captures.single()
        cardAt(tracker, 200, true)
        val probe = restart.probe()
        val later = DashboardRestart(1, "")
        later.observe(tracker.snapshot(100), false)
        later.observe(tracker.snapshot(200), true)
        later.observe(tracker.snapshot(300), false, captures::add)
        val secondDrop = captures[1]
        val next = later.probe()
        val (code, output) = Node.run(stdin = """
            const sensor = {state:'12', last_updated:'A'};
            const root = {hass:{connected:true, states:{'sensor.temperature':sensor}}, _curView:0,
                lovelace:{config:{views:[{entity:'sensor.temperature'}]}}};
            const document = {querySelector: key => key === 'hui-root' ? root : {shadowRoot:document}};
            $initial;
            sensor.last_updated = 'B'; // Last update on the old socket.
            root.hass.connected = false;
            $drop;
            root.hass.connected = true;
            console.log($probe);
            sensor.last_updated = 'C';
            console.log($probe);
            const assert = require('node:assert/strict');
            // A second drop missed the page entirely. The first probe must seed again.
            assert.equal($next, false);
            // Or native loss arrived before the old page saw its socket close.
            $secondDrop;
            sensor.last_updated = 'D';
            assert.equal($next, false);
            sensor.last_updated = 'E';
            assert.equal($next, true);
        """.trimIndent())
        assertEquals(output, 0, code)
        val (cached, fresh) = output.trim().lines().map { it.toBooleanStrict() }
        restart.check(tracker.snapshot(200), { it(cached) }, { 200L })
        assertEquals(false, cardAt(tracker, 200, true)!!.usable)
        assertTrue(saved.isEmpty())
        restart.check(tracker.snapshot(300), { it(fresh) }, { 300L })
        assertTrue(cardAt(tracker, 300, true)!!.usable)
        assertEquals("20000,60000,20000;200,0,100", saved.single())
    }

    @Test fun aMissingEntityBaselineCannotDeclareReadyOrTeachAFalseTime() {
        Node.assumeAvailable()
        val (code, output) = Node.run(stdin = """
            const room = {state:'on', last_updated:'old'};
            const study = {state:'off', last_updated:'old'};
            const desk = {state:'on', last_updated:'old'};
            const states = {'light.room':room, 'light.study':study, 'light.desk':desk};
            let root = {hass:{connected:true, states}, _curView:0,
                lovelace:{config:{views:[{entity:'light.room'}, {entities:['light.study']}]}}};
            const document = {querySelector: key => key === 'hui-root' ? root : {shadowRoot:document}};
            const arm = () => ${restart.probe(arm = true)};
            const probe = () => ${restart.probe()};
            console.log(probe()); // No shutdown on this page.
            arm();
            console.log(probe());
            root._curView = 1;
            console.log(probe());
            study.last_updated = 'new';
            root.lovelace.config.views[1].entities.push('light.desk');
            console.log(probe()); // The desk joined the view after arming.
            root = {hass:root.hass, lovelace:root.lovelace, _curView:1};
            console.log(probe()); // A reload lost all earlier observations.
            study.last_updated = 'newer';
            console.log(probe()); // Only one of two refreshed.
            states['light.desk'] = {state:'unavailable', last_updated:'new'};
            console.log(probe());
            states['light.desk'] = {state:'off', last_updated:'newer'};
            console.log(probe());
            const nextEpisode = () => ${DashboardRestart(2, "").probe()};
            require('node:assert/strict').equal(nextEpisode(), false);
        """.trimIndent())
        assertEquals(output, 0, code)
        val results = output.trim().lines().map { it.toBooleanStrict() }
        assertEquals(List(7) { false } + true, results)

        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.SHUTTING_DOWN, 0L) }
        cardAt(tracker, 1, false)
        for ((i, fresh) in results.withIndex()) {
            val at = 1000L + i * 1000L
            cardAt(tracker, at, true)
            restart.check(tracker.snapshot(at), { it(fresh) }, { at })
            assertEquals(i == results.lastIndex, cardAt(tracker, at, true)!!.usable)
            assertEquals(i == results.lastIndex, saved.isNotEmpty())
        }
        assertEquals("20000,60000,20000;1000,0,7000", saved.single())
    }

    private fun DashboardRestart.startScript(): String {
        var js: String? = null
        readStarting { script, _ -> js = script }
        return js!!
    }

    /** This start's feed, as the page's script hands it over. */
    private fun DashboardRestart.hears(answer: String?) = readStarting { _, result -> result(answer) }

    private fun heard(done: Any?, total: Any?, names: String = "null", phase: String = "setup") =
        """{"phase":"$phase","done":$done,"total":$total,"names":$names}"""

    /** Stopping until 10 s, then the page is back while Panel Assistant is not. The dashboard is usually ready at 100 s. */
    private fun pageBackFirst() = HaLifecycle().apply {
        notice(HaLifecyclePhase.SHUTTING_DOWN, 0L)
        cardAt(this, 1_000L, true)
        cardAt(this, 5_000L, false)
        cardAt(this, 10_000L, true)
    }

    @Test fun theDashboardPageHearsOneFeedPerConnectionAndOnlyFromThisStart() {
        Node.assumeAvailable()
        pageBackFirst()
        val (code, output) = Node.run(stdin = """
            const assert = require('node:assert/strict');
            let sent = [], stopped = 0, refuse = false, loads = [], titles = {};
            // The page's library: a reconnect repeats every subscription that did not opt out.
            const newConnection = () => ({socket: null, live: [], hear: [],
              open() { this.socket = {}; this.hear = []; const again = this.live.filter(s => s.again); this.live = [];
                again.forEach(s => this.subscribeMessage(s.callback, s.message)); },
              async subscribeMessage(callback, message, options) {
                sent.push(message.type);
                if (refuse) throw {code: 'unknown_command'};
                const one = {callback, message, again: options?.resubscribe !== false};
                this.live.push(one); this.hear.push(callback);
                return async () => { stopped++; this.hear = this.hear.filter(c => c !== callback); this.live = this.live.filter(s => s !== one); };
              },
              say(message) { this.hear.slice().forEach(c => c(message)); }});
            const hass = {connected: true, connection: newConnection(),
              localize: key => titles[key], loadBackendTranslation: async (kind, domains) => { loads.push([kind, ...domains]); }};
            const document = {querySelector: key => key === 'home-assistant' ? {hass} : null};
            const ask = () => ${restart.startScript()};
            const settle = () => new Promise(resolve => setImmediate(resolve));
            const setup = (done, active) => ({phase: 'setup', elapsed: 9, integrations: {total: 204, done, failed: ['cloud']}, active});
            const show = label => console.log(label + ' ' + JSON.stringify(ask()));
            (async () => {
              const page = hass.connection;
              assert.equal(ask(), null); // No socket yet.
              assert.equal(sent.length, 0);

              page.open(); ask(); // Back on the server that is still stopping.
              page.say({phase: 'running', elapsed: 180, integrations: {total: 204, done: 204, failed: []}, active: {}});
              await settle();
              show('stale'); show('stale');
              assert.equal(sent.length, 1);
              assert.equal(stopped, 1);

              page.open(); ask(); ask(); // This start.
              assert.equal(sent.length, 2);
              page.say(setup(140, {shelly: 5.8, eufy_robovac: 101, mqtt: 7, workday: 5}));
              show('first');
              titles['component.eufy_robovac.title'] = 'Eufy RoboVac'; titles['component.mqtt.title'] = 'MQTT';
              show('titled');
              page.say(setup(142, {shelly: 7.8, workday: 7, mqtt: 9, tado: 1})); // One more waits, not shown yet.
              show('later');
              assert.deepEqual(loads, [['title', 'eufy_robovac', 'mqtt', 'shelly', 'workday']]);
              page.say(setup(144, {shelly: 9.8, tado: 3, nina: 2, ovo_energy: 1, bad: 'long'})); // Now it is, and others wait behind it.
              ask(); ask();
              assert.deepEqual(loads.slice(1), [['title', 'tado', 'nina', 'ovo_energy']]);

              page.open(); // A second drop on the same page: the old count has gone and one subscription replaces it.
              show('dropped');
              assert.equal(sent.length, 3);
              assert.equal(page.hear.length, 1);
              page.say(setup(150, {}));
              show('again');

              hass.connection = newConnection(); hass.connection.open(); // The page reloaded.
              show('reloaded');
              assert.equal(sent.length, 4);
              hass.connection.say(setup(203, {eufy_robovac: 170}));
              show('last');
              hass.connection.say({phase: 'wrap_up', integrations: {total: 204, done: 204}, active: {}});
              show('wrapping');
              hass.connection.say({phase: 'running', integrations: {total: 204, done: 204}, active: {}});
              await settle();
              show('finished'); show('finished');
              assert.equal(sent.length, 4);
              assert.equal(hass.connection.hear.length, 0);

              refuse = true; hass.connection.open(); // Before 2026.12 the command is unknown.
              show('older'); await settle(); show('older');
              assert.equal(sent.length, 5);
              hass.connected = false; hass.connection.open();
              assert.equal(ask(), null);
              assert.equal(sent.length, 5);

              hass.connected = true; refuse = false; ask();
              for (const bad of [null, 7, 'setup', [], {}, {phase: 3}, {phase: 'setup'},
                  {phase: 'setup', integrations: 'x', active: 'y'}, {phase: 'setup', integrations: {total: null, done: 0}, active: []},
                  {phase: 'setup', integrations: {total: 5, done: 1}, active: {a: 'long', b: null}}]) {
                hass.connection.say(bad); show('bad');
              }
            })();
        """.trimIndent())
        assertEquals(output, 0, code)
        val answers = output.trim().lines().groupBy({ it.substringBefore(' ') }, { it.substringAfter(' ') })
        fun said(label: String, index: Int = 0): StartProgress? {
            restart.hears(answers.getValue(label)[index])
            return restart.starting
        }
        for (silent in listOf("stale", "dropped", "reloaded", "older")) {
            assertTrue(silent, answers.getValue(silent).all { it == "null" })
        }
        assertEquals(StartProgress(IntegrationsSetUp(140, 204), listOf("Eufy robovac", "Mqtt", "Shelly")), said("first"))
        assertEquals(StartProgress(IntegrationsSetUp(140, 204), listOf("Eufy RoboVac", "MQTT", "Shelly")), said("titled"))
        assertEquals(StartProgress(IntegrationsSetUp(142, 204), listOf("MQTT", "Shelly", "Workday")), said("later"))
        assertEquals(StartProgress(IntegrationsSetUp(150, 204), emptyList()), said("again"))
        assertEquals(StartProgress(IntegrationsSetUp(203, 204), listOf("Eufy RoboVac")), said("last"))
        assertEquals(StartProgress(null, emptyList()), said("wrapping"))
        // This start has ended, so an older list Panel Assistant left behind stays unused.
        assertEquals(StartProgress(null, emptyList()), said("finished"))
        assertEquals(StartProgress(null, emptyList()), said("finished", 1))
        val bad = answers.getValue("bad").indices.map { said("bad", it) }
        assertEquals(List(6) { null }, bad.take(6))
        assertEquals(List(2) { StartProgress(null, null) }, bad.subList(6, 8))
        assertEquals(listOf(StartProgress(null, emptyList()), StartProgress(IntegrationsSetUp(1, 5), emptyList())), bad.drop(8))
    }

    @Test fun theCountReplacesOnlyTheReloadingLineAndNeverMovesTheTrack() {
        val tracker = pageBackFirst()
        val before = (11_000L..99_000L step 1_000L).associateWith { cardAt(tracker, it, true)!! }
        assertTrue(before.values.all { haLifecycleDetail(it) == R.string.ha_reloading_detail && it.startingIntegrations.isEmpty() })
        // One slow integration holds the count at 203 for minutes.
        for ((at, plain) in before) {
            restart.hears(heard(203, 204, """["Eufy RoboVac"]"""))
            val card = cardAt(tracker, at, true)!!
            assertEquals(R.string.ha_integrations_set_up, haLifecycleDetail(card))
            assertEquals("only the words differ at $at",
                plain.copy(setUp = IntegrationsSetUp(203, 204), startingIntegrations = listOf("Eufy RoboVac")), card)
        }
        val late = cardAt(tracker, 200_000L, true)!!
        assertEquals("late is still late", R.string.ha_past_usual, haLifecycleDetail(late))
        assertEquals(100_000L, late.overdueMs)
        assertEquals(listOf("Eufy RoboVac"), late.startingIntegrations)

        restart.check(tracker.snapshot(20_000), { it(true) }, { 20_000L })
        val usable = cardAt(tracker, 21_000L, true)!!
        assertEquals(R.string.ha_dashboard_ready, haLifecycleDetail(usable))
        assertEquals(listOf("Eufy RoboVac"), usable.startingIntegrations)
        assertEquals("the learned time is this panel's own", "20000,60000,20000;10000,0,10000", saved.single())
    }

    @Test fun aCountThatMakesNoSenseIsNotShown() {
        val tracker = pageBackFirst()
        for (answer in listOf(null, "null", "true", "[]", "{", heard(0, null), heard(null, 204), heard(0, 0), heard(5, 4), heard(-1, 4),
            heard("\"3\"", 4), heard(1.5, 4), heard(3, 4, phase = "preparing"), heard(4, 4, phase = "wrap_up"), heard(4, 4, phase = "starting"))) {
            restart.hears(heard(3, 4))
            assertEquals(R.string.ha_integrations_set_up, haLifecycleDetail(cardAt(tracker, 20_000L, true)!!))
            restart.hears(answer)
            assertEquals("$answer", R.string.ha_reloading_detail, haLifecycleDetail(cardAt(tracker, 20_000L, true)!!))
        }
        val long = "x".repeat(65)
        restart.hears(heard(3, 4, """["A","$long","B\u0007","","C"]"""))
        assertEquals("names follow the same bounds as Panel Assistant's", listOf("A"), cardAt(tracker, 20_000L, true)!!.startingIntegrations)
    }

    @Test fun namesComeFromThePageWhileItAnswersAndOtherwiseFromPanelAssistant() {
        val tracker = pageBackFirst()
        restart.hears(heard(140, 204, """["Eufy RoboVac","MQTT"]"""))
        assertEquals("before Panel Assistant is back", listOf("Eufy RoboVac", "MQTT"), cardAt(tracker, 20_000L, true)!!.startingIntegrations)
        tracker.onNativeNotice(HaLifecycleNotice(HaLifecyclePhase.STARTING, HaLifecycleReason.RESTART, 25_000, 100_000, listOf("Vacuum")), 25_000)
        fun names() = cardAt(tracker, 26_000L, true)!!.startingIntegrations
        assertEquals("never both", listOf("Eufy RoboVac", "MQTT"), names())
        restart.hears(heard(204, 204, "[]"))
        assertEquals("the page says nothing is waiting", emptyList<String>(), names())
        restart.hears(heard(204, 204))
        assertEquals("the page's list was unreadable", listOf("Vacuum"), names())
        restart.hears("null")
        assertEquals(listOf("Vacuum"), names())
        restart.hears(heard(140, 204, """["MQTT"]"""))
        tracker.notice(HaLifecyclePhase.READY, 30_000L)
        assertEquals(emptyList<String>(), haLifecycleCard(HaLifecycleState.BACK_ONLINE, tracker.snapshot(30_000L), true, restart = restart)
            .startingIntegrations)
    }

    @Test fun anAnswerFromAnEarlierConnectionIsDropped() {
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.SHUTTING_DOWN, 0L) }
        val asked = mutableListOf<(String?) -> Unit>()
        fun ask() = restart.readStarting { _, result -> asked += result }
        cardAt(tracker, 1_000L, true)
        ask()
        assertTrue("the page is still on the server that is stopping", asked.isEmpty())
        cardAt(tracker, 5_000L, false)
        ask()
        assertTrue(asked.isEmpty())
        assertEquals(R.string.ha_reloading_detail, haLifecycleDetail(cardAt(tracker, 10_000L, true)!!))
        ask()
        asked.single()(heard(140, 204))
        assertEquals(R.string.ha_integrations_set_up, haLifecycleDetail(cardAt(tracker, 11_000L, true)!!))
        ask()
        cardAt(tracker, 12_000L, false)
        assertNull("a drop forgets the count", restart.starting)
        cardAt(tracker, 13_000L, true)
        asked.last()(heard(141, 204))
        assertEquals("asked before the drop", R.string.ha_reloading_detail, haLifecycleDetail(cardAt(tracker, 14_000L, true)!!))
        ask()
        asked.last()(heard(3, 204))
        assertEquals(IntegrationsSetUp(3, 204), cardAt(tracker, 15_000L, true)!!.setUp)
    }

    @Test fun nativeAuthWithAnOldConnectedPageStillNeedsAFreshRendererConnection() {
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.SHUTTING_DOWN, 0L) }
        cardAt(tracker, 0L, true)
        tracker.onSocketAuthenticated(10_000)
        assertEquals(HaRestartStep.STARTING, cardAt(tracker, 11_000L, true)!!.step)
        cardAt(tracker, 12_000L, false)
        assertEquals(HaRestartStep.RELOADING, cardAt(tracker, 13_000L, true)!!.step)
    }

    @Test fun anUnmeasuredStartupCanBecomeUsableWithoutTeachingAPartialSample() {
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.STARTING, 0L, null) }
        assertEquals(HaRestartStep.RELOADING, cardAt(tracker, 10_000, true)!!.step)
        restart.check(tracker.snapshot(10_000), { it(true) }, { 10_000L })
        assertTrue(saved.isEmpty())
        assertTrue(cardAt(tracker, 11_000, true)!!.usable)
    }

    @Test fun phaseMediansRejectAnOutlierAndMalformedHistory() {
        val measured = DashboardRestart(1, "bad;5000,2000,1000;1000,1000,9000;3000,300000,3000;1,2,-1")
        assertEquals(listOf(3000L, 2000L, 3000L), measured.durations)
    }

    @Test fun reloadingAheadOfTheUsualTimeFillsTheStepsBehindAndStopsCountingDown() {
        // Maintainer, 2026-12-18: the pill jumped to Reloading while the bar stayed in Starting and the
        // countdown kept running, with the dashboard visibly redrawing.
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L)
            notice(HaLifecyclePhase.STARTING, 10_000L, elapsedMs = 10_000L)
        }
        val starting = cardAt(tracker, 50_000L, dashboardConnected = false)!!
        assertEquals(listOf(max, max * 2 / 3, 0), starting.fills)
        assertEquals(50_000L, starting.remainingMs)
        assertEquals(R.string.ha_until_dashboard, haLifecycleDetail(starting))
        // Halfway through the usual time this panel's dashboard reconnects.
        val reloading = cardAt(tracker, 50_000L, dashboardConnected = true)!!
        assertEquals(HaRestartStep.RELOADING, reloading.step)
        assertEquals("every part behind the current step is full", listOf(max, max, 0), reloading.fills)
        assertNull("an estimate already beaten is not counted down", reloading.remainingMs)
        assertNull(reloading.overdueMs)
        assertEquals(R.string.ha_reloading_detail, haLifecycleDetail(reloading))
        // As time passes the current part follows the timeline and nothing goes back.
        var previous = reloading
        for (now in 51_000L..99_000L step 1_000L) {
            val next = cardAt(tracker, now, dashboardConnected = true)!!
            assertTrue("never backwards at $now", next.fills.indices.all { next.fills[it] >= previous.fills[it] })
            assertNull("the hero stays the step word at $now", next.remainingMs)
            previous = next
        }
        assertEquals(listOf(max, max, max), previous.fills)
    }

    @Test fun startingAheadOfTheTimelineFillsStopping() {
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L)
            notice(HaLifecyclePhase.STARTING, 10_000L, elapsedMs = 10_000L)
        }
        // Home Assistant is starting at a fifth of the usual time, so stopping is done.
        val card = cardAt(tracker, 20_000L)!!
        assertEquals(listOf(max, max / 6, 0), card.fills)
        assertEquals("starting still counts down to the usual time", 80_000L, card.remainingMs)
    }

    @Test fun reloadingBehindTheUsualTimeKeepsTheTimelineAndShowsTheStep() {
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L)
            notice(HaLifecyclePhase.STARTING, 40_000L, elapsedMs = 40_000L)
        }
        cardAt(tracker, 76_000L, true)
        val card = cardAt(tracker, 90_000L, dashboardConnected = true)!!
        assertEquals(listOf(max, max, max * 7 / 10), card.fills)
        assertNull(card.remainingMs)
        assertEquals(R.string.ha_reloading_detail, haLifecycleDetail(card))
    }

    @Test fun anOverdueRestartSitsFullAndCountsUpWithoutRunningBackwards() {
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.STARTING, 0L, elapsedMs = 0L, expectedMs = 30_000L) }
        val card = cardAt(tracker, 124_000L)!!
        assertEquals("the usual time is used up; the step name and pill say where it is", listOf(max, max, max), card.fills)
        assertEquals(HaRestartStep.STARTING, card.step)
        assertNull(card.remainingMs)
        assertEquals(24_000L, card.overdueMs)
        assertEquals("+0:24", "+" + haLifecycleClock(card.overdueMs!!))
        assertEquals(R.string.ha_past_usual, haLifecycleDetail(card))
        val reloading = cardAt(tracker, 124_000L, dashboardConnected = true)!!
        assertEquals("a late reload counts up too", 24_000L, reloading.overdueMs)
        assertEquals(listOf(max, max, max), reloading.fills)
        assertEquals(R.string.ha_past_usual, haLifecycleDetail(reloading))
    }

    @Test fun anUnmeasuredRestartShowsItsStepWithNoCountdownOrPartialFill() {
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.STARTING, 0L, elapsedMs = null, expectedMs = null) }
        val card = cardAt(tracker, 20_000L)!!
        assertEquals(HaRestartStep.STARTING, card.step)
        assertEquals(listOf(max, 0, 0), card.fills)
        assertNull(card.remainingMs)
        assertNull(card.overdueMs)
        assertNull(card.usualMs)
        assertEquals(R.string.ha_not_measured, haLifecycleDetail(card))
        val powerCut = HaLifecycle().apply { notice(HaLifecyclePhase.STARTING, 0L, elapsedMs = null) }
        assertEquals("no known start, so no countdown", R.string.ha_not_measured, haLifecycleDetail(cardAt(powerCut, 20_000L)!!))
        val reloading = haLifecycleCard(HaLifecycleState.STARTING, tracker.snapshot(20_000L), true)
        assertEquals(listOf(max, max, 0), reloading.fills)
        assertNull(reloading.remainingMs)
        assertEquals(R.string.ha_reloading_detail, haLifecycleDetail(reloading))
    }

    @Test fun aDashboardReconnectingWhileHomeAssistantStartsIsTheReloadingStep() {
        // Seen on hardware: the dashboard reconnected a minute before Home Assistant reported ready.
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L)
            notice(HaLifecyclePhase.STARTING, 40_000L, elapsedMs = 40_000L)
        }
        cardAt(tracker, 72_000L, true)
        val card = cardAt(tracker, 80_000L, dashboardConnected = true)!!
        assertEquals(HaRestartStep.RELOADING, card.step)
        assertEquals(listOf(max, max, max * 2 / 5), card.fills)
        assertNull("the dashboard is redrawing, so the hero is the step, not a countdown", card.remainingMs)
        assertNull(card.restartedInMs)
        assertNull("the card closes once Home Assistant is ready with the dashboard connected",
            cardAt(tracker.apply { notice(HaLifecyclePhase.READY, 90_000L) }, 91_000L, dashboardConnected = true))
    }

    @Test fun aReloadPastTheUsualTimeSaysItIsLateInsteadOfStillReloading() {
        // Production 2026-10-09: dashboards reconnected within a minute, Home Assistant reported ready
        // 395 s after it stopped against a usual 113 s, and the card kept saying the dashboard was
        // reloading under a "+4:40" clock, so it looked frozen.
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L, expectedMs = 113_000L)
            notice(HaLifecyclePhase.STARTING, 40_000L, elapsedMs = 40_000L, expectedMs = 113_000L)
        }
        val onTime = cardAt(tracker, 80_000L, dashboardConnected = true)!!
        assertEquals(R.string.ha_reloading_detail, haLifecycleDetail(onTime))
        val late = cardAt(tracker, 395_000L - 1_000L, dashboardConnected = true)!!
        assertEquals(HaRestartStep.RELOADING, late.step)
        assertEquals(R.string.ha_past_usual, haLifecycleDetail(late))
        assertNull("the card closes at ready with the dashboard connected",
            cardAt(tracker.apply { notice(HaLifecyclePhase.READY, 395_000L) }, 395_500L, dashboardConnected = true))
    }

    @Test fun backOnlineIsTheReloadingStepAndSaysHowLongTheRestartTook() {
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.STARTING, 0L, elapsedMs = 50_000L)
            notice(HaLifecyclePhase.READY, 63_000L)
        }
        val card = cardAt(tracker, 67_000L)!!
        assertEquals(HaRestartStep.RELOADING, card.step)
        assertNull("no countdown once Home Assistant is up", card.remainingMs)
        assertEquals("past the usual time the track is full", listOf(max, max, max), card.fills)
        assertEquals(113_000L, card.restartedInMs)
    }

    @Test fun homeAssistantReadyEarlyFillsTheTrackOnEveryPanel() {
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.STARTING, 0L, elapsedMs = 30_000L)
            notice(HaLifecyclePhase.READY, 30_000L)
        }
        // Ready at 60% of the usual time, with this panel's dashboard still to reconnect.
        assertEquals(listOf(max, max, max), cardAt(tracker, 31_000L)!!.fills)
    }

    @Test fun theReloadingStepEndsWhenTheDashboardReconnects() {
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.STARTING, 0L)
            notice(HaLifecyclePhase.READY, 10_000L)
        }
        val snap = tracker.snapshot(11_000L)
        assertEquals(HaLifecycleState.BACK_ONLINE, haLifecycleNoticeState(snap, null))
        assertEquals(HaLifecycleState.BACK_ONLINE, haLifecycleNoticeState(snap, live(frontendConnected = false)))
        assertNull(haLifecycleNoticeState(snap, live(frontendConnected = true)))
    }

    @Test fun anUnexplainedOutageHasNoTrack() {
        val tracker = HaLifecycle().apply { onDisconnected(0L) }
        val card = cardAt(tracker, 10_000L)!!
        assertNull(card.step)
        assertEquals(listOf(0, 0, 0), card.fills)
    }

    @Test fun timesAreExactNeverRoundedToAVaguerUnit() {
        assertEquals(HaExactDuration(null, 113L), haExactDuration(113_308L))
        assertEquals(HaExactDuration(null, 180L), haExactDuration(180_000L))
        assertEquals(HaExactDuration(6L, 20L), haExactDuration(380_000L))
        assertEquals("1:13", haLifecycleClock(72_100L))
        assertEquals("0:01", haLifecycleClock(1L))
    }

    @Test fun theScaleRuleGrowsWithASmallPanelButIsCappedAtTheLogicalDensity() {
        assertEquals(1f, PanelTokens.scale(480f, 1f), 0.001f)
        assertEquals(1.4125f, PanelTokens.scale(1200f, 1.4125f), 0.001f)
        assertEquals("a bigger screen alone does not grow the card", 1f, PanelTokens.scale(4000f, 1f), 0.001f)
        assertEquals(2f / 3f, PanelTokens.scale(320f, 1f), 0.001f)
        assertTrue("a broken density never collapses the card", PanelTokens.scale(1200f, 0f) > 0f)
    }

    private fun live(frontendConnected: Boolean) = RendererAdmissionRuntime.Live(1L, null, frontendConnected, null)
}
