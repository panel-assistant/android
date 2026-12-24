# Changes to the vendored Sendspin sources

The vendored trees under `third_party/` are upstream copies with only the pruning listed in [`THIRD_PARTY.md`](THIRD_PARTY.md) and the changes below. Re-apply these after any upstream bump.

## 1. No inbound WebSocket listener (`sendspin-cpp/src/connection_manager.cpp`)

The client normally listens on port 8928 so a server can dial in. The panel app only ever connects out to Panel Assistant, so nothing else should be able to reach the client. With `SendspinClientConfig::server_port == 0` (which the JNI shim sets) `maybe_start_ws_server()` never starts the server. The only other reader of `server_port` is the `set_port()` call that configures the server object, which then stays unstarted; `SendspinWsServer::stop()` and `tick()` are no-ops for an unstarted host server.

## 2. Android logging (`sendspin-cpp/src/platform/logging.h`)

The host `SS_LOG*` macros write to stderr, which Android discards. When `__ANDROID__` is defined they call `__android_log_print` with tag `sendspin` at the matching priority, keeping the runtime level filter; the non-Android host path is unchanged. `libhapaneld_sendspin.so` links `log`.

## 3. Build-level changes (no source edits)

- `-U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0` on the `noise_c` target only. noise-c `src/protocol/patterns.c` (`noise_pattern_expand`) `memchr`s `NOISE_MAX_TOKENS - 2` bytes over a shorter static pattern array; bionic's FORTIFY aborts the first handshake (`FORTIFY: memchr: prevented 62-byte read from 10-byte buffer`). ESP-IDF has no FORTIFY, so upstream never sees it. The proper fix is a bounded loop in `patterns.c` upstream.
- FetchContent is redirected to the vendored trees: `FETCHCONTENT_FULLY_DISCONNECTED=ON` and `FETCHCONTENT_SOURCE_DIR_{ARDUINOJSON,MICRO_FLAC,NOISE_C}` point at `third_party/`, so configure never touches the network. The optional third codec is disabled (`SENDSPIN_ENABLE_OPUS=OFF`) and its library is not vendored; micro-flac is still compiled because `src/decoder.cpp` references it unconditionally, but the app advertises PCM only.

## Exact diff

Paths are relative to `third_party/sendspin-cpp/`.

```diff
--- a/src/connection_manager.cpp
+++ b/src/connection_manager.cpp
@@ -1179,6 +1179,10 @@
     if (this->ws_server_ == nullptr || this->ws_server_->is_started() || !this->is_accepting()) {
         return ProtocolTask::NO_DEADLINE;
     }
+    // ha-paneld: server_port 0 disables the inbound listener; only connect_to() reaches the client.
+    if (this->client_->config_.server_port == 0) {
+        return ProtocolTask::NO_DEADLINE;
+    }
     if (now_us < this->ws_server_start_retry_time_us_) {
         return ms_until(this->ws_server_start_retry_time_us_, now_us);
     }
--- a/src/platform/logging.h
+++ b/src/platform/logging.h
@@ -55,6 +55,18 @@
 // Runtime log level - defaults to INFO, settable by the application (e.g., via command line)
 inline int ss_host_log_level = SS_LOG_INFO;

+#ifdef __ANDROID__
+// ha-paneld: route host logging to logcat (tag "sendspin") instead of stderr.
+#include <android/log.h>
+// clang-format off
+#define SS_LOG_ANDROID_(lvl, prio, tag, fmt, ...) do { if (ss_host_log_level >= (lvl)) __android_log_print((prio), "sendspin", "%s: " fmt, tag __VA_OPT__(,) __VA_ARGS__); } while(0)
+#define SS_LOGE(tag, fmt, ...) SS_LOG_ANDROID_(SS_LOG_ERROR,   ANDROID_LOG_ERROR,   tag, fmt __VA_OPT__(,) __VA_ARGS__)
+#define SS_LOGW(tag, fmt, ...) SS_LOG_ANDROID_(SS_LOG_WARN,    ANDROID_LOG_WARN,    tag, fmt __VA_OPT__(,) __VA_ARGS__)
+#define SS_LOGI(tag, fmt, ...) SS_LOG_ANDROID_(SS_LOG_INFO,    ANDROID_LOG_INFO,    tag, fmt __VA_OPT__(,) __VA_ARGS__)
+#define SS_LOGD(tag, fmt, ...) SS_LOG_ANDROID_(SS_LOG_DEBUG,   ANDROID_LOG_DEBUG,   tag, fmt __VA_OPT__(,) __VA_ARGS__)
+#define SS_LOGV(tag, fmt, ...) SS_LOG_ANDROID_(SS_LOG_VERBOSE, ANDROID_LOG_VERBOSE, tag, fmt __VA_OPT__(,) __VA_ARGS__)
+// clang-format on
+#else
 // clang-format off
 #define SS_LOGE(tag, fmt, ...) do { if (ss_host_log_level >= SS_LOG_ERROR)   fprintf(stderr, "E %s: " fmt "\n", tag __VA_OPT__(,) __VA_ARGS__); } while(0)
 #define SS_LOGW(tag, fmt, ...) do { if (ss_host_log_level >= SS_LOG_WARN)    fprintf(stderr, "W %s: " fmt "\n", tag __VA_OPT__(,) __VA_ARGS__); } while(0)
@@ -62,6 +74,7 @@
 #define SS_LOGD(tag, fmt, ...) do { if (ss_host_log_level >= SS_LOG_DEBUG)   fprintf(stderr, "D %s: " fmt "\n", tag __VA_OPT__(,) __VA_ARGS__); } while(0)
 #define SS_LOGV(tag, fmt, ...) do { if (ss_host_log_level >= SS_LOG_VERBOSE) fprintf(stderr, "V %s: " fmt "\n", tag __VA_OPT__(,) __VA_ARGS__); } while(0)
 // clang-format on
+#endif  // __ANDROID__

 namespace sendspin {

```

## 4. Comment wording (`sendspin-cpp/cmake/sources.cmake`)

One upstream comment in the core source list named upstream's contributor-notes file, which is not vendored. The vendored copy reads "see upstream contributor notes on #ifdef discipline" instead. Comment only; no build effect.

## 5. App-supplied WebSocket transport (`sendspin-cpp/cmake/host.cmake`, and `transport/`)

The host build's client connection is IXWebSocket, a socket of its own. The panel carries Sendspin inside its existing Panel Assistant session instead, so there is no second connection, no second TLS trust and no endpoint to reach. With `SENDSPIN_HOST_TRANSPORT_DIR` set (our `CMakeLists.txt` points it at `transport/`), `host.cmake` takes `client_connection.cpp` from that directory instead of the IXWebSocket sources, searches it before `src/host` for headers, and neither fetches nor links IXWebSocket; `src/host/network_info.cpp` is still used. IXWebSocket is no longer vendored.

`transport/` holds:

- `client_connection.{h,cpp}`: `SendspinClientConnection` with the IXWebSocket class's interface and behaviour (open, complete messages into the inbound ring, close reporting, the released-while-connecting close), carried by a bridge: `start()` queues an open request for the app, sends queue frames, and the app (media/VoiceStreamPlayer.kt) delivers the open, messages and close back. The app answers the open at once (the session is already up), sends each queued frame as the session command `panel_assistant/voice_stream_frame`, delivers each `sendspin` session event in session order, and reports the close when the session ends. Each connection has a transport id, so frames for a replaced one are dropped.
- `bridge.h`: the app side of the bridge for the JNI shim (`nTakeOutbound`, `nDeliver`, `nWake`).
- `server_connection.h`, `ws_server.h`: stand-ins for the inbound listener, which never starts (patch 1 already keeps it off).

```diff
--- a/cmake/host.cmake	2026-10-07 01:44:47.569923615 +0000
+++ b/cmake/host.cmake	2026-10-07 01:44:47.577889339 +0000
@@ -10,6 +10,12 @@
     #   - src: private implementation headers
     # ESP networking headers live in src/esp/ (only added to ESP builds).
     # =========================================================================
+    # SENDSPIN_HOST_TRANSPORT_DIR (patch): an application-supplied WebSocket transport replaces the
+    # IXWebSocket one. Its directory provides client_connection.{h,cpp}, server_connection.h and
+    # ws_server.h, and is searched before src/host; IXWebSocket is then neither fetched nor linked.
+    if(SENDSPIN_HOST_TRANSPORT_DIR)
+        target_include_directories(${TARGET_LIB} PUBLIC ${SENDSPIN_HOST_TRANSPORT_DIR})
+    endif()
     target_include_directories(${TARGET_LIB} PUBLIC ${SOURCE_DIR}/src/host)
     target_include_directories(${TARGET_LIB} PUBLIC ${SOURCE_DIR}/include)
     target_include_directories(${TARGET_LIB} PRIVATE ${SOURCE_DIR}/src)
@@ -21,7 +27,12 @@
     # =========================================================================
     # Host networking sources (IXWebSocket-based implementations)
     # =========================================================================
-    target_sources(${TARGET_LIB} PRIVATE ${SENDSPIN_HOST_SOURCES})
+    if(SENDSPIN_HOST_TRANSPORT_DIR)
+        target_sources(${TARGET_LIB} PRIVATE ${SENDSPIN_HOST_TRANSPORT_DIR}/client_connection.cpp
+                                             ${SOURCE_DIR}/src/host/network_info.cpp)
+    else()
+        target_sources(${TARGET_LIB} PRIVATE ${SENDSPIN_HOST_SOURCES})
+    endif()

     # =========================================================================
     # Compiler settings
@@ -86,17 +97,19 @@
         target_link_libraries(${TARGET_LIB} PUBLIC micro_opus)
     endif()

-    # IXWebSocket (WebSocket server/client for host networking)
-    set(USE_TLS OFF CACHE BOOL "" FORCE)
-    set(USE_ZLIB OFF CACHE BOOL "" FORCE)
-    FetchContent_Declare(
-        IXWebSocket
-        GIT_REPOSITORY https://github.com/machinezone/IXWebSocket.git
-        GIT_TAG        v12.0.1
-        GIT_SHALLOW    TRUE
-    )
-    FetchContent_MakeAvailable(IXWebSocket)
-    target_link_libraries(${TARGET_LIB} PUBLIC ixwebsocket)
+    if(NOT SENDSPIN_HOST_TRANSPORT_DIR)
+        # IXWebSocket (WebSocket server/client for host networking)
+        set(USE_TLS OFF CACHE BOOL "" FORCE)
+        set(USE_ZLIB OFF CACHE BOOL "" FORCE)
+        FetchContent_Declare(
+            IXWebSocket
+            GIT_REPOSITORY https://github.com/machinezone/IXWebSocket.git
+            GIT_TAG        v12.0.1
+            GIT_SHALLOW    TRUE
+        )
+        FetchContent_MakeAvailable(IXWebSocket)
+        target_link_libraries(${TARGET_LIB} PUBLIC ixwebsocket)
+    endif()

     # Threading support (for shim implementations)
     find_package(Threads REQUIRED)
```

## 6. Player START transport receipt (`sendspin-cpp/include/sendspin/{client,player_role}.h`, `sendspin-cpp/src/{client_dispatch,inbox,player_role,player_role_impl}.*`)

The Android bridge uses the receive timestamp of each START to match its audio writer to the stream's session event. For player START, JSON dispatch widens the transport's low clock word against the nearest epoch, including a small clock lead from consecutive frames stamped in the same microsecond. The player carries the receipt with each queued START through its inbox and listener callback. The default listener forwards to the existing no-argument callback.

## 7. Main loop waits for work (`sendspin-cpp/include/sendspin/client.h`, `sendspin-cpp/src/{client.cpp,inbox.h}`)

Upstream expects `loop()` to be called on a timer. `wait_for_work()` lets the panel's main loop sleep until the inbox has something for it, and `wake()` ends that sleep for the app's own reasons. Everything another thread queues for the main loop sets its topic bit in `Inbox::set_bit_locked()`, so the signal is raised there. The wait has its own flag because a drain may leave a topic bit set.

```diff
--- a/include/sendspin/client.h
+++ b/include/sendspin/client.h
@@ -408,6 +408,13 @@ public:
     /// task and does not wait for this call.
     void loop();

+    /// @brief Blocks until loop() has something to deliver or wake() is called, or for at most
+    /// `timeout_ms`. Call from the main loop.
+    void wait_for_work(uint32_t timeout_ms);
+
+    /// @brief Ends the current wait_for_work(), or the next one. Any thread.
+    void wake();
+
     // ========================================
     // Role registration (call before start())
     // ========================================
--- a/src/client.cpp
+++ b/src/client.cpp
@@ -671,6 +671,14 @@ void SendspinClient::loop() {
     this->drain_inbox();
 }

+void SendspinClient::wait_for_work(uint32_t timeout_ms) {
+    this->event_state_->inbox.wait(timeout_ms);
+}
+
+void SendspinClient::wake() {
+    this->event_state_->inbox.wake();
+}
+
 void SendspinClient::request_persist() {
     this->event_state_->persist_slot.merge(merge_persist_request, PersistRequest{});
 }
--- a/src/inbox.h
+++ b/src/inbox.h
@@ -24,6 +24,8 @@
 #include <array>
 #include <atomic>
 #include <cassert>
+#include <chrono>
+#include <condition_variable>
 #include <cstddef>
 #include <cstdint>
 #include <mutex>
@@ -195,6 +197,27 @@ public:
         return n;
     }

+    /// @brief Blocks the main loop until something was queued or wake() was called since the last
+    /// wait, or for at most `timeout_ms`.
+    ///
+    /// Waits on its own flag, not on the topic bits: a drain may leave a bit set on purpose (stream
+    /// params behind a held END), and waiting on the bits would then spin. Built for an Android API
+    /// below 30, as here, the timed wait uses the wall clock, so a clock stepped back can lengthen
+    /// it. Correctness therefore rests on the signal; the timeout only recovers a *_CLEARED event
+    /// the full ring dropped.
+    void wait(uint32_t timeout_ms) {
+        std::unique_lock<std::mutex> lock(this->mutex_);
+        this->work_ready_.wait_for(lock, std::chrono::milliseconds(timeout_ms),
+                                   [this] { return this->signalled_; });
+        this->signalled_ = false;
+    }
+
+    /// @brief Ends the current wait(), or the next one if none is running. Any thread.
+    void wake() {
+        std::lock_guard<std::mutex> lock(this->mutex_);
+        this->signal_locked();
+    }
+
     /// @brief Discards all pending ring events
     void reset_events() {
         std::lock_guard<std::mutex> lock(this->mutex_);
@@ -207,6 +230,13 @@ private:
     /// @brief Sets `bit` in the dirty-topic mask. Caller must hold `mutex_`
     void set_bit_locked(uint32_t bit) {
         this->pending_.fetch_or(bit, std::memory_order_release);
+        this->signal_locked();
+    }
+
+    /// @brief Ends the main loop's wait(). Caller must hold `mutex_`
+    void signal_locked() {
+        this->signalled_ = true;
+        this->work_ready_.notify_one();
     }

     /// @brief Clears `bit` in the dirty-topic mask. Caller must hold `mutex_`
@@ -232,6 +262,7 @@ private:

     // Struct fields
     std::mutex mutex_;
+    std::condition_variable work_ready_;
     std::array<InboxEvent, EVENT_CAPACITY> events_{};

     // size_t fields
@@ -243,6 +274,9 @@ private:
     // copy-pasted bind() reusing a bit, which would otherwise drop wakeups intermittently.
     uint32_t claimed_bits_{INBOX_TOPIC_EVENTS};
     std::atomic<uint32_t> pending_{0};
+
+    // 8-bit fields
+    bool signalled_{false};  // Work or a wake() since the last wait(). Guarded by mutex_
 };

 /// @brief Pushes a lifecycle event, logging a drop if the ring is full
```
