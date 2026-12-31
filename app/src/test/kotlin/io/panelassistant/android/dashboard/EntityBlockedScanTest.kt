package io.panelassistant.android.dashboard

import android.content.Context
import android.content.ContextWrapper
import android.database.Cursor
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.*
import io.panelassistant.android.testsupport.scratchDirectory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.tools.ToolProvider

@OptIn(ExperimentalCoroutinesApi::class)
class EntityBlockedScanTest {
    @Test fun completedCountCannotActivateABlockedSubset() = runIsolated("count-blocked")
    @Test fun completeCountAppliesImmediately() = runIsolated("count-complete")
    @Test fun firstEnableWithoutCountWaitsForTheCompleteScan() = runIsolated("fresh-complete")
    @Test fun firstEnableWithoutCountHonorsNonIgnorableBlocks() = runIsolated("fresh-blocked")
    @Test fun pinDuringBlockPreservesPreviouslyProtectedIds() = runIsolated("pin")
    @Test fun pinBeyondLimitRollsBackDuringBlockedScan() = runIsolated("pin-limit")

    class Scenario(private val dir: File, private val scenario: String) : Runnable {
        @Volatile private var cards = """{"type":"entity","entity":"light.old"}"""
        @Volatile private var extraViews = ""
        private val mixed = """{"type":"entity","entity":"light.new"},{"type":"custom:auto-entities","filter":{"include":[{}]}}"""
        private val reads = AtomicInteger()
        private val panel = object : ContextWrapper(null) {
            override fun getFilesDir() = dir
            override fun getNoBackupFilesDir() = dir
            override fun getDatabasePath(name: String) = File(dir, name)
            override fun getApplicationContext() = this
        }
        private val queue = TestScope()
        private lateinit var config: Config
        private lateinit var manager: EntityLearningManager

        private fun settle(): JSONObject {
            val deadline = System.nanoTime() + 20_000_000_000L
            while (manager.syncRunning()) {
                check(System.nanoTime() < deadline) { "scan timed out" }
                queue.runCurrent()
                Thread.sleep(5)
            }
            val status = JSONObject(manager.statusJson())
            assertEquals("scan error", "", status.getString("error"))
            assertTrue(status.getLong("last_sync_at") > 0L)
            assertEquals(3, manager.catalogCount() ?: -1)
            return status
        }

        private fun enable(count: Boolean, blocked: Boolean) {
            if (blocked) {
                // Fresh opt-in can allow ordinary compatibility warnings. A diagnostic limit cannot be waived.
                if (count) cards = mixed else extraViews = "," +
                    (0..EntityCatalogIssuePersistence.MAX_ISSUE_GROUPS).joinToString(",") { index ->
                        """{"path":"blocked-$index","cards":[{"type":"custom:auto-entities","filter":{"template":"template-$index"}}]}"""
                    }
            }
            assertFalse(config.dashboardEntityLearningEnabled)
            if (count) {
                assertTrue(manager.syncNow("entity-filter-count"))
                val counted = settle()
                assertEquals(blocked, counted.getBoolean("automatic_activation_blocked"))
                assertEquals(1, counted.getInt("desired_count"))
                assertFalse(config.dashboardEntityFilterEnabled)
                assertTrue(config.dashboardEntityFilterIds.isEmpty())
            }
            val before = reads.get()
            assertTrue(manager.setEnabled(true))
            // Hold the refresh until the enable-time subscription has been captured.
            val immediate = config.dashboardEntityFilterEnabled to config.dashboardEntityFilterIds
            val settled = settle()
            assertTrue(reads.get() > before)
            val expected = if (blocked) emptyList() else listOf("light.old")
            assertEquals("immediate subscription", if (count) (!blocked to expected) else (false to emptyList<String>()), immediate)
            assertEquals(blocked, settled.getBoolean("automatic_activation_blocked"))
            assertEquals(!blocked, config.dashboardEntityLearningApplied)
            assertEquals(!blocked, config.dashboardEntityFilterEnabled)
            assertEquals("settled subscription", expected, config.dashboardEntityFilterIds)
        }

        private fun pinAtLimit() {
            assertTrue(manager.setEnabled(true))
            settle()
            cards = mixed
            assertTrue(manager.syncNow())
            assertTrue(settle().getBoolean("automatic_activation_blocked"))
            val installed = (listOf("light.old") + List(EntityFilterProtocol.MAX_ENTITY_IDS - 1) { "sensor.s$it" }).sorted()
            assertTrue(config.commitDashboardEntitySubscription(true, installed, applied = true))
            // A pin already covered by the full selection still fits.
            manager.setOverride("light.old", "pinned", false)
            assertEquals(installed, config.dashboardEntityFilterIds)
            val rejected = runCatching { manager.setOverride("sensor.extra", "pinned", false) }.exceptionOrNull()
            assertEquals("a blocked pin must not overflow the renderer", installed.size, config.dashboardEntityFilterIds.size)
            assertTrue(rejected is IllegalArgumentException)
            assertTrue(config.dashboardEntityFilterEnabled)
            assertEquals(installed, config.dashboardEntityFilterIds)
            assertEquals(mapOf("light.old" to "pinned"), config.dashboardEntityOverrides)
            val row = JSONObject(manager.entitiesJson("sensor.extra", "all", 1, 0)).getJSONArray("items").getJSONObject(0)
            assertFalse("the rejected pin must also roll back in the store", row.getBoolean("pinned"))
        }

        private fun pin() {
            assertTrue(manager.setEnabled(true))
            settle()
            val original = listOf("light.old")
            assertEquals(original, config.dashboardEntityFilterIds)
            cards = mixed
            assertTrue(manager.syncNow())
            assertTrue(settle().getBoolean("automatic_activation_blocked"))
            assertEquals(original, config.dashboardEntityFilterIds)
            assertTrue(runCatching { manager.activate(true) }.exceptionOrNull() is IllegalArgumentException)
            manager.setOverrides(original, false, "auto", false)
            assertEquals("bulk Auto must keep the last complete selection", original, config.dashboardEntityFilterIds)
            manager.setOverrides(listOf("light.new"), false, "auto", false)
            assertEquals("bulk Auto must not install a blocked fragment", original, config.dashboardEntityFilterIds)
            manager.setPromotionPolicy(staticRefs = true, runtimeRefs = false)
            assertEquals("policy edit must not install a blocked fragment", original, config.dashboardEntityFilterIds)
            manager.setPromotionPolicy(staticRefs = true, runtimeRefs = true)
            assertEquals(original, config.dashboardEntityFilterIds)
            assertTrue(JSONObject(manager.setOverride("sensor.extra", "pinned", false)).getBoolean("ok"))
            assertTrue(config.dashboardEntityFilterEnabled)
            assertEquals(listOf("light.old", "sensor.extra"), config.dashboardEntityFilterIds)
            assertTrue(JSONObject(manager.statusJson()).getBoolean("automatic_activation_blocked"))
            assertTrue(JSONObject(manager.setOverride("sensor.extra", "forced_exclude", true)).getBoolean("ok"))
            assertEquals(original, config.dashboardEntityFilterIds)
            manager.setOverrides(listOf("sensor.extra"), false, "pinned", false)
            assertEquals(listOf("light.old", "sensor.extra"), config.dashboardEntityFilterIds)
            cards = """{"type":"entity","entity":"light.new"}"""
            assertTrue(manager.syncNow())
            assertFalse(settle().getBoolean("automatic_activation_blocked"))
            assertEquals("clean scan reapplies Auto", listOf("light.new", "sensor.extra"), config.dashboardEntityFilterIds)
            assertTrue(JSONObject(manager.activate(true)).getBoolean("ok"))
            assertEquals(listOf("light.new", "sensor.extra"), config.dashboardEntityFilterIds)
        }

        override fun run() {
            val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                install(WebSockets)
                routing {
                    get("/api/config") { call.respondText("{}") }
                    get("/api/states") {
                        call.respondText("""[{"entity_id":"light.old","state":"on","attributes":{}},
                            {"entity_id":"light.new","state":"off","attributes":{}},
                            {"entity_id":"sensor.extra","state":"1","attributes":{}}]""")
                    }
                    webSocket("/api/websocket") {
                        send(Frame.Text("""{"type":"auth_required"}"""))
                        incoming.receive()
                        send(Frame.Text("""{"type":"auth_ok"}"""))
                        for (frame in incoming) {
                            val cmd = JSONObject((frame as Frame.Text).readText())
                            val answer: Any = when (cmd.getString("type")) {
                                "auth/current_user" -> JSONObject("""{"id":"fixture","is_admin":true}""")
                                "get_panels" -> JSONObject()
                                "lovelace/dashboards/list" -> JSONArray("""[{"url_path":"test-board","title":"Test"}]""")
                                "lovelace/config" -> {
                                    reads.incrementAndGet()
                                    JSONObject("""{"views":[{"cards":[$cards]}$extraViews]}""")
                                }
                                "config/entity_registry/list_for_display" -> JSONObject("""{"entities":[]}""")
                                else -> JSONArray()
                            }
                            send(Frame.Text(JSONObject().put("id", cmd.getInt("id"))
                                .put("type", "result").put("success", true).put("result", answer).toString()))
                        }
                    }
                }
            }.start(wait = false)
            try {
                val port = runBlocking { server.engine.resolvedConnectors().single().port }
                val prefs = fakePreferences(initial = mapOf(
                    "ha_url" to "http://127.0.0.1:$port", "ha_token" to "test-token",
                    "panel_id" to "test-panel", "friendly_name" to "Test panel",
                    "home_dashboard" to "/test-board", "dashboard_entity_learning" to false,
                    "dashboard_entity_auto_static" to true,
                ))
                config = Config(prefs.instance)
                manager = EntityLearningManager(panel, config, queue, onFilterChanged = {})
                manager.start()
                when (scenario) {
                    "count-blocked" -> enable(count = true, blocked = true)
                    "count-complete" -> enable(count = true, blocked = false)
                    "fresh-complete" -> enable(count = false, blocked = false)
                    "fresh-blocked" -> enable(count = false, blocked = true)
                    "pin" -> pin()
                    "pin-limit" -> pinAtLimit()
                    else -> error(scenario)
                }
            } finally {
                if (::manager.isInitialized) manager.close()
                queue.cancel()
                queue.runCurrent()
                server.stop(100, 1000)
            }
        }
    }

    // Isolate Android SQLite stubs as in EntityEvidenceManagerRoutesTest. All app classes
    // (including the manager, store and schema) are defined from their original bytecode.
    private fun runIsolated(scenario: String) {
        assumeFalse(BuildConfig.ENTITY_FILTER_CENTRAL_ONLY)
        val dir = scratchDirectory("scan-case").toFile()
        try {
            val sources = mapOf(
                "SQLiteOpenHelper" to """
                    package android.database.sqlite;
                    import android.content.Context;
                    public abstract class SQLiteOpenHelper {
                        private final String path;
                        private final int version;
                        private SQLiteDatabase db;
                        public SQLiteOpenHelper(Context ctx, String file, SQLiteDatabase.CursorFactory f, int v, android.database.DatabaseErrorHandler handler) {
                            path = ctx.getDatabasePath(file).getAbsolutePath()+".jdbc";
                            version = v;
                        }
                        public SQLiteDatabase getReadableDatabase() { return getWritableDatabase(); }
                        public synchronized SQLiteDatabase getWritableDatabase() {
                            if(db == null) {
                                boolean fresh = !new java.io.File(path).exists();
                                db = new SQLiteDatabase(path, version);
                                onConfigure(db);
                                if(fresh) onCreate(db);
                                onOpen(db);
                            }
                            return db;
                        }
                        public void setWriteAheadLoggingEnabled(boolean enabled) {}
                        public void onConfigure(SQLiteDatabase db) {}
                        public abstract void onCreate(SQLiteDatabase db);
                        public abstract void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion);
                        public void onDowngrade(SQLiteDatabase db, int oldVersion, int newVersion) {}
                        public void onOpen(SQLiteDatabase db) {}
                        public void close() throws Exception { if(db != null) db.close(); }
                    }
                """,
                "SQLiteDatabase" to """
                    package android.database.sqlite;
                    import android.database.Cursor;
                    import java.sql.*;
                    import java.lang.reflect.Proxy;
                    public class SQLiteDatabase {
                        public interface CursorFactory {}
                        final Connection db;
                        final int version;
                        final String path;
                        boolean success;
                        SQLiteDatabase(String path, int version) {
                            this.path=path;
                            this.version=version;
                            try { db=DriverManager.getConnection("jdbc:sqlite:"+path); }
                            catch(Exception e) { throw new RuntimeException(e); }
                        }
                        public String getPath(){return path;}
                        public int getVersion(){return version;}
                        public void setForeignKeyConstraintsEnabled(boolean enabled) { }
                        public boolean isOpen() throws Exception { return !db.isClosed(); }
                        public void close() throws Exception { db.close(); }
                        public void beginTransaction() throws Exception { success=false; db.setAutoCommit(false); }
                        public void setTransactionSuccessful() { success=true; }
                        public void endTransaction() throws Exception {
                            if(success) db.commit(); else db.rollback();
                            db.setAutoCommit(true);
                        }
                        private PreparedStatement bind(String sql,Object[] args) throws Exception {
                            PreparedStatement s=db.prepareStatement(sql);
                            if(args!=null) for(int i=0;i<args.length;i++) s.setObject(i+1,args[i]);
                            return s;
                        }
                        public void execSQL(String sql) throws Exception { execSQL(sql,null); }
                        public void execSQL(String sql,Object[] args) throws Exception {
                            try(PreparedStatement s=bind(sql,args)) { s.execute(); }
                        }
                        public int delete(String table,String where,String[] args) throws Exception {
                            try(PreparedStatement s=bind("DELETE FROM "+table+" WHERE "+where,args)) { return s.executeUpdate(); }
                        }
                        public SQLiteStatement compileStatement(String sql) throws Exception {
                            return new SQLiteStatement(bind(sql,null));
                        }
                        public Cursor rawQuery(String sql,String[] args) throws Exception {
                            PreparedStatement s=bind(sql,args);
                            ResultSet r=s.executeQuery();
                            return (Cursor)Proxy.newProxyInstance(Cursor.class.getClassLoader(), new Class[]{Cursor.class},(p,m,a)->{
                                int col=(a!=null && a[0] instanceof Integer) ? 1+(int)a[0] : 0;
                                switch(m.getName()) {
                                    case "moveToNext": case "moveToFirst": return r.next();
                                    case "getString": return r.getString(col);
                                    case "getInt": return r.getInt(col);
                                    case "getLong": return r.getLong(col);
                                    case "isNull": return r.getObject(col)==null;
                                    case "close": r.close(); s.close(); return null;
                                    default: throw new AssertionError(m.getName());
                                }
                            });
                        }
                    }
                """,
                "SQLiteStatement" to """
                    package android.database.sqlite;
                    import java.sql.PreparedStatement;
                    public class SQLiteStatement {
                        final PreparedStatement s;
                        SQLiteStatement(PreparedStatement s){ this.s=s; }
                        public void bindLong(int i,long n) throws Exception { s.setLong(i,n); }
                        public void bindString(int i,String v) throws Exception { s.setString(i,v); }
                        public void clearBindings() throws Exception { s.clearParameters(); }
                        public long executeInsert() throws Exception { s.executeUpdate(); return -1L; }
                        public void close() throws Exception { s.close(); }
                    }
                """,
            ).map { (name, source) -> File(dir, "$name.java").apply { writeText(source) } }
            val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler())
            compiler.getStandardFileManager(null, null, null).use { files ->
                val cp = listOf(Context::class.java, Cursor::class.java).map {
                    File(it.protectionDomain.codeSource.location.toURI()).path
                }.distinct().joinToString(File.pathSeparator)
                check(compiler.getTask(null, files, null, listOf("-classpath", cp, "-d", dir.path), null,
                    files.getJavaFileObjectsFromFiles(sources)).call())
            }
            val loader = object : ClassLoader(Scenario::class.java.classLoader) {
                @Synchronized override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    val path = name.replace('.', '/') + ".class"
                    val platform = name.startsWith("android.database.sqlite.") && File(dir, path).exists()
                    if (!platform && name != "android.database.DatabaseErrorHandler" && !name.startsWith("io.panelassistant.android.")) return super.loadClass(name, resolve)
                    val type = findLoadedClass(name) ?: run {
                        val bytes = if (platform) File(dir, path).readBytes()
                            else requireNotNull(parent.getResourceAsStream(path)) { name }.use { it.readBytes() }
                        defineClass(name, bytes, 0, bytes.size)
                    }
                    if (resolve) resolveClass(type)
                    return type
                }
            }
            val case = loader.loadClass(Scenario::class.java.name).getConstructor(File::class.java, String::class.java).newInstance(dir, scenario)
            (case as Runnable).run()
        } finally {
            dir.deleteRecursively()
        }
    }
}
