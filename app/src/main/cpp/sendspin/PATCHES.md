# Changes to the vendored Sendspin sources

The vendored trees under `third_party/` are upstream copies with only the pruning listed in [`THIRD_PARTY.md`](THIRD_PARTY.md) and the changes below. Re-apply these after any upstream bump.

## 1. Android's monotonic clock (`sendspin-cpp/src/platform/time.h`)

On Linux the library reads `CLOCK_MONOTONIC_RAW`, and Android defines `__linux__`. AudioTrack timestamps and `System.nanoTime()` are `CLOCK_MONOTONIC`, and the app reports playback times on that clock, so on Android the library reads it too.

## 2. Android logging (`sendspin-cpp/src/platform/logging.h`)

The host `SS_LOG*` macros write to stderr, which Android discards. When `__ANDROID__` is defined they call `__android_log_print` with tag `sendspin` at the matching priority, keeping the runtime level filter; the non-Android host path is unchanged. `libhapaneld_sendspin.so` links `log`.

## 3. Build-level changes (no source edits)

- `-U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0` on the `noise_c` target only. noise-c `src/protocol/patterns.c` (`noise_pattern_expand`) `memchr`s `NOISE_MAX_TOKENS - 2` bytes over a shorter static pattern array; bionic's FORTIFY aborts the first handshake (`FORTIFY: memchr: prevented 62-byte read from 10-byte buffer`). ESP-IDF has no FORTIFY, so upstream never sees it. The proper fix is a bounded loop in `patterns.c` upstream.
- FetchContent is redirected to the vendored trees: `FETCHCONTENT_FULLY_DISCONNECTED=ON` and `FETCHCONTENT_SOURCE_DIR_{ARDUINOJSON,MICRO_FLAC,NOISE_C}` point at `third_party/`, so configure never touches the network. The optional third codec is disabled (`SENDSPIN_ENABLE_OPUS=OFF`) and its library is not vendored; micro-flac is still compiled because `src/decoder.cpp` references it unconditionally, but the app advertises PCM only.

## 4. Comment wording (`sendspin-cpp/cmake/sources.cmake`)

One upstream comment in the core source list named upstream's contributor-notes file, which is not vendored. The vendored copy reads "see upstream contributor notes on #ifdef discipline" instead. Comment only; no build effect.

## 5. App-supplied WebSocket transport (`sendspin-cpp/cmake/host.cmake`, and `transport/`)

The host build's client connection is IXWebSocket, a socket of its own. The panel carries Sendspin inside its existing Panel Assistant session instead, so there is no second connection, no second TLS trust and no endpoint to reach. With `SENDSPIN_HOST_TRANSPORT_DIR` set (our `CMakeLists.txt` points it at `transport/`), `host.cmake` takes `client_connection.cpp` from that directory instead of the IXWebSocket sources, searches it before `src/host` for headers, and neither fetches nor links IXWebSocket; `src/host/network_info.cpp` is still used. IXWebSocket is no longer vendored.

`transport/` holds:

- `client_connection.{h,cpp}`: `SendspinClientConnection` with the IXWebSocket class's interface and behaviour (open, complete messages into the inbound ring, close reporting, the released-while-connecting close), carried by a bridge: `start()` queues an open request for the app, sends queue frames, and the app (media/VoiceStreamPlayer.kt) delivers the open, messages and close back. The app answers the open at once (the session is already up), sends each queued frame as the session command `panel_assistant/voice_stream_frame`, delivers each `sendspin` session event in session order, and reports the close when the session ends. Each connection has a transport id, so frames for a replaced one are dropped.
- `bridge.h`: the app side of the bridge for the JNI shim (`nTakeOutbound`, `nDeliver`, `nWake`).
- `server_connection.h`, `ws_server.h`: stand-ins for the inbound listener, which the shim turns off (`accept_inbound_connections = false`).

## 6. Player START transport receipt (`sendspin-cpp/include/sendspin/{client,player_role}.h`, `sendspin-cpp/src/{client_dispatch,inbox,player_role,player_role_impl}.*`)

The Android bridge uses the receive timestamp of each START to match its audio writer to the stream's session event. `widen_time_stamp_us()` takes the nearest epoch, so a stamp slightly ahead of the clock, which consecutive frames received in the same microsecond get, is not read as an old one. The player carries the receipt with each queued START through its inbox and listener callback. The default listener forwards to the existing no-argument callback.

## 7. Main loop waits for work (`sendspin-cpp/include/sendspin/client.h`, `sendspin-cpp/src/{client.cpp,inbox.h}`)

Upstream expects `loop()` to be called on a timer. `wait_for_work()` lets the panel's main loop sleep until the inbox has something for it, and `wake()` ends that sleep for the app's own reasons. Everything another thread queues for the main loop sets its topic bit in `Inbox::set_bit_locked()`, so the signal is raised there. The wait has its own flag because a drain may leave a topic bit set.

## Exact diff

Paths are relative to `third_party/sendspin-cpp/`. Change 4, a comment, is not repeated here.

```diff
--- a/cmake/host.cmake
+++ b/cmake/host.cmake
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
@@ -105,17 +116,19 @@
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
--- a/include/sendspin/client.h
+++ b/include/sendspin/client.h
@@ -462,6 +462,13 @@
     /// Safety Summary).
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
--- a/include/sendspin/player_role.h
+++ b/include/sendspin/player_role.h
@@ -100,7 +100,8 @@
 /// @brief Listener for player role events
 ///
 /// THREAD SAFETY: on_audio_output() fires on the sync task's background thread.
-/// Implementations must be thread-safe for this method. on_stream_start(), on_stream_end(),
+/// Implementations must be thread-safe for this method. on_stream_start_received(),
+/// on_stream_start(), on_stream_end(),
 /// on_volume_changed(), on_mute_changed(), and on_output_delay_changed()
 /// fire on the main loop thread via drain_events(). The listener must outlive the role.
 class PlayerRoleListener {
@@ -126,6 +127,11 @@
     /// @brief Called when a new audio stream starts
     virtual void on_stream_start() {}

+    /// @brief Called when a stream starts with its transport receipt in local monotonic microseconds
+    ///
+    /// The default implementation calls on_stream_start().
+    virtual void on_stream_start_received(int64_t /*received_us*/) { this->on_stream_start(); }
+
     /// @brief Called when the audio stream ends
     ///
     /// Also fires when a server/activate takes the player role out of the session's active roles,
--- a/src/client.cpp
+++ b/src/client.cpp
@@ -889,6 +889,14 @@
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
--- a/src/client_dispatch.cpp
+++ b/src/client_dispatch.cpp
@@ -517,7 +517,7 @@
             // The parser fills only the sections in `take`.
 #ifdef SENDSPIN_ENABLE_PLAYER
             if (stream_msg.player.has_value()) {
-                this->player_->impl_->handle_stream_start(stream_msg.player.value());
+                this->player_->impl_->handle_stream_start(stream_msg.player.value(), timestamp);
             }
 #endif

--- a/src/inbound_ring.h
+++ b/src/inbound_ring.h
@@ -238,8 +238,9 @@
 /// @param stamp The low 32 bits of the earlier reading.
 /// @param now   The current platform_time_us().
 inline int64_t widen_time_stamp_us(uint32_t stamp, int64_t now) {
-    // Unsigned subtraction of the low words gives the age modulo 2^32 us.
-    return now - static_cast<uint32_t>(static_cast<uint32_t>(now) - stamp);
+    // ha-paneld: the nearest epoch, since the app may stamp a frame slightly ahead of the clock to keep
+    // frames within one microsecond distinct.
+    return now + static_cast<int32_t>(stamp - static_cast<uint32_t>(now));
 }

 // ============================================================================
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
@@ -99,6 +101,8 @@
     /// consumer drops a mismatch so an event queued before a teardown cannot act after it (see
     /// event_is_current()).
     uint32_t epoch{0};
+    /// Transport receipt of a player STREAM_START. Other events leave this zero.
+    int64_t received_us{0};
 };

 // ============================================================================
@@ -200,6 +204,27 @@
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
@@ -212,6 +237,13 @@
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
@@ -237,6 +269,7 @@

     // Struct fields
     std::mutex mutex_;
+    std::condition_variable work_ready_;
     std::array<InboxEvent, EVENT_CAPACITY> events_{};

     // size_t fields
@@ -248,6 +281,9 @@
     // copy-pasted bind() reusing a bit, which would otherwise drop wakeups intermittently.
     uint32_t claimed_bits_{INBOX_TOPIC_EVENTS};
     std::atomic<uint32_t> pending_{0};
+
+    // 8-bit fields
+    bool signalled_{false};  // Work or a wake() since the last wait(). Guarded by mutex_
 };

 /// @brief Pushes a payload-free lifecycle event, logging a drop if the ring is full
@@ -257,16 +293,17 @@
 /// not defaulted, because an event stamped 0 by omission reads as "the role was never torn
 /// down". `error_level` logs the drop at ERROR rather than WARN: use it for events whose loss
 /// wedges the stream (player START/END), not for the idempotent CLEARED events. `serial` is the
-/// event's InboxEvent::serial.
+/// event's InboxEvent::serial and `received_us` its InboxEvent::received_us.
 /// @return false when the event was dropped, for a producer that must make up for its loss.
 inline bool push_event_or_log(Inbox* inbox, InboxEventType type, uint8_t code, const char* tag,
                               const char* what, uint32_t epoch, bool error_level = false,
-                              uint16_t serial = 0) {
+                              uint16_t serial = 0, int64_t received_us = 0) {
     InboxEvent event{};
     event.type = type;
     event.code = code;
     event.serial = serial;
     event.epoch = epoch;
+    event.received_us = received_us;
     if (inbox == nullptr || !inbox->push_event(event)) {
         if (error_level) {
             SS_LOGE(tag, "Inbox event ring full; dropping %s", what);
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

--- a/src/platform/time.h
+++ b/src/platform/time.h
@@ -58,7 +58,7 @@
 /// @return Microseconds elapsed since an arbitrary epoch (CLOCK_MONOTONIC_RAW on Linux,
 /// steady_clock elsewhere).
 inline int64_t platform_time_us() {
-#if defined(__linux__)
+#if defined(__linux__) && !defined(__ANDROID__)  // ha-paneld: AudioTrack timestamps are CLOCK_MONOTONIC
     timespec ts{};
     clock_gettime(CLOCK_MONOTONIC_RAW, &ts);
     auto now = std::chrono::seconds(ts.tv_sec) + std::chrono::nanoseconds(ts.tv_nsec);
--- a/src/player_role.cpp
+++ b/src/player_role.cpp
@@ -446,7 +446,8 @@
     return true;
 }

-void PlayerRole::Impl::handle_stream_start(const PlayerStreamPayload& player) {
+void PlayerRole::Impl::handle_stream_start(const PlayerStreamPayload& player,
+                                           int64_t received_us) {
     PlayerStreamParams player_obj = player.params;
     const uint32_t generation = this->cleanup_generation.load(std::memory_order_acquire);
     bool header_sent = false;
@@ -529,7 +530,8 @@
     // teardown that runs before the drain takes them leaves a START the drain discards and params
     // it never applies (see drain_events()).
     this->event_state->stream_params_slot.write(PlayerStreamParams{player_obj}, generation);
-    this->enqueue_stream_event(PlayerStreamCallbackType::STREAM_START, generation, ordinal);
+    this->enqueue_stream_event(PlayerStreamCallbackType::STREAM_START, generation, ordinal,
+                               received_us);
 }

 void PlayerRole::Impl::handle_stream_end() const {
@@ -725,7 +727,7 @@
                     }
                     this->stream_active = true;
                     if (this->listener) {
-                        this->listener->on_stream_start();
+                        this->listener->on_stream_start_received(event.received_us);
                     }
                     this->sync_task->signal_stream_start(event.serial);
                     // The sync task sets TASK_RUNNING asynchronously after this signal, so the
@@ -792,7 +794,7 @@
 // ============================================================================

 void PlayerRole::Impl::enqueue_stream_event(PlayerStreamCallbackType event, uint32_t generation,
-                                            uint16_t ordinal) const {
+                                            uint16_t ordinal, int64_t received_us) const {
     // A dropped STREAM_START would leave the sync task waiting for its start signal forever;
     // a dropped STREAM_END would leave the consumer believing the stream is still active. Both
     // wedge the stream, so log the drop at ERROR (the helper defaults to WARN, which suits the
@@ -800,7 +802,7 @@
     push_event_or_log(
         this->inbox, InboxEventType::PLAYER_STREAM, static_cast<uint8_t>(event), TAG,
         event == PlayerStreamCallbackType::STREAM_START ? "STREAM_START" : "STREAM_END", generation,
-        /*error_level=*/true, ordinal);
+        /*error_level=*/true, ordinal, received_us);
 }

 void PlayerRole::Impl::load_output_delay() {
--- a/src/player_role_impl.h
+++ b/src/player_role_impl.h
@@ -113,7 +113,7 @@
     /// @return false when the message is a protocol error per roles/player/v1.md "Audio Chunks
     /// (Binary)" and the caller must close the connection; true when handed over or discarded.
     bool handle_binary(InboundMessage& message, bool takes_audio);
-    void handle_stream_start(const PlayerStreamPayload& player);
+    void handle_stream_start(const PlayerStreamPayload& player, int64_t received_us);
     void handle_stream_end() const;
     void handle_stream_clear();
     /// @brief A stream/clear with from_timestamp: discards the audio at or after `from_us` and
@@ -172,9 +172,10 @@
     // ========================================

     /// Queues a stream lifecycle event stamped with `generation`, which the drain compares
-    /// against the live counter before dispatching it, and carrying a STREAM_START's `ordinal`.
+    /// against the live counter before dispatching it, and carrying a STREAM_START's `ordinal`
+    /// and transport receipt.
     void enqueue_stream_event(PlayerStreamCallbackType event, uint32_t generation,
-                              uint16_t ordinal) const;
+                              uint16_t ordinal, int64_t received_us = 0) const;
     void load_output_delay();
     void persist_output_delay() const;
     uint16_t get_effective_output_delay_ms() const;
```
