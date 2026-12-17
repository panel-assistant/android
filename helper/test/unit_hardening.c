// Hardening unit tests: Finding 4 (strict wire numeric parsing), Finding 5 (critical package
// protection), Finding 7 (bounded DENSITY / FONTSCALE and strict SCREEN ON|OFF), and Part 4
// bounds/overflow contracts. Included from unit.c so it shares CHECK(), dispatch_reply(), and the
// open/sysexec wrappers without bloating unit.c.

static void test_critical_pkg_hardening(void) {
    static const char *const added[] = {
        "com.android.webview",
        "com.google.android.webview",
        "com.android.providers.settings",
    };
    for (size_t i = 0; i < sizeof added / sizeof added[0]; i++) {
        CHECK(is_critical_pkg(added[i]), "is_critical_pkg protects %s\n", added[i]);
        char prefix_only[96];
        snprintf(prefix_only, sizeof prefix_only, "%s.extra", added[i]);
        CHECK(!is_critical_pkg(prefix_only), "is_critical_pkg is exact for %s, not a prefix\n", added[i]);

        char cmd[128], out[64];
        sysexec_stub_reset();
        snprintf(cmd, sizeof cmd, "STOP %s", added[i]);
        dispatch_reply(cmd, out, sizeof out);
        CHECK(strcmp(out, "ERR\n") == 0, "STOP refuses critical %s (got '%s')\n", added[i], out);
        CHECK(sysexec_stub_count_argv_calls() == 0, "STOP executes nothing for critical %s\n", added[i]);

        sysexec_stub_reset();
        snprintf(cmd, sizeof cmd, "DISABLE %s", added[i]);
        dispatch_reply(cmd, out, sizeof out);
        CHECK(strcmp(out, "ERR\n") == 0, "DISABLE refuses critical %s (got '%s')\n", added[i], out);
        CHECK(sysexec_stub_count_argv_calls() == 0, "DISABLE executes nothing for critical %s\n", added[i]);

        sysexec_stub_reset();
        snprintf(cmd, sizeof cmd, "RELOAD %s", added[i]);
        dispatch_reply(cmd, out, sizeof out);
        CHECK(strcmp(out, "ERR\n") == 0, "RELOAD refuses critical %s (got '%s')\n", added[i], out);
        CHECK(sysexec_stub_count_argv_calls() == 0, "RELOAD executes nothing for critical %s\n", added[i]);

        sysexec_stub_reset();
        snprintf(cmd, sizeof cmd, "OVERLAY %s deny", added[i]);
        dispatch_reply(cmd, out, sizeof out);
        CHECK(strcmp(out, "ERR\n") == 0, "OVERLAY deny refuses critical %s (got '%s')\n", added[i], out);
        CHECK(sysexec_stub_count_argv_calls() == 0, "OVERLAY deny executes nothing for critical %s\n", added[i]);
    }
    // PA_HANDBACK relies on handing HOME to stock AOSP/vendor launchers, so launcher3 stays non-critical.
    CHECK(!is_critical_pkg("com.android.launcher3"),
          "is_critical_pkg keeps com.android.launcher3 eligible for PA_HANDBACK\n");
}

static void test_display_and_fontscale_bounds(void) {
    char out[64];
    static const char *const good_density[] = { "DENSITY 80", "DENSITY 240", "DENSITY 640", "DENSITY reset" };
    for (size_t i = 0; i < sizeof good_density / sizeof good_density[0]; i++) {
        sysexec_stub_reset();
        dispatch_reply(good_density[i], out, sizeof out);
        CHECK(strcmp(out, "OK\n") == 0, "%s is accepted (got '%s')\n", good_density[i], out);
        CHECK(sysexec_stub_count_argv_calls() == 1, "%s runs wm density once\n", good_density[i]);
    }
    static const char *const bad_density[] = {
        "DENSITY 0", "DENSITY 79", "DENSITY 641", "DENSITY 999999",
        "DENSITY 080", "DENSITY +240", "DENSITY -240",
        "DENSITY 240 extra", "DENSITY reset extra", "DENSITY 240x",
    };
    for (size_t i = 0; i < sizeof bad_density / sizeof bad_density[0]; i++) {
        sysexec_stub_reset();
        dispatch_reply(bad_density[i], out, sizeof out);
        CHECK(strcmp(out, "ERR\n") == 0, "%s is rejected (got '%s')\n", bad_density[i], out);
        CHECK(sysexec_stub_count_argv_calls() == 0, "%s executes nothing\n", bad_density[i]);
    }

    static const char *const good_scale[] = {
        "FONTSCALE 0.5", "FONTSCALE 0.50", "FONTSCALE 0.50000006", "FONTSCALE 0.85",
        "FONTSCALE 0.9999999", "FONTSCALE 1", "FONTSCALE 1.0", "FONTSCALE 1.00000000",
        "FONTSCALE 1.15", "FONTSCALE 1.4999999", "FONTSCALE 1.5", "FONTSCALE 1.50",
        "FONTSCALE 1.50000000", "FONTSCALE reset",
    };
    for (size_t i = 0; i < sizeof good_scale / sizeof good_scale[0]; i++) {
        sysexec_stub_reset();
        dispatch_reply(good_scale[i], out, sizeof out);
        CHECK(strcmp(out, "OK\n") == 0, "%s is accepted (got '%s')\n", good_scale[i], out);
        CHECK(sysexec_stub_count_argv_calls() == 1, "%s runs settings once\n", good_scale[i]);
    }
    static const char *const bad_scale[] = {
        "FONTSCALE 0", "FONTSCALE 0.49", "FONTSCALE 0.4999999", "FONTSCALE 0.49999997",
        "FONTSCALE 1.51", "FONTSCALE 1.5000001", "FONTSCALE 1.50000006", "FONTSCALE 1.6",
        "FONTSCALE 2.0", "FONTSCALE .5", "FONTSCALE 1.", "FONTSCALE 00.5", "FONTSCALE 01.0",
        "FONTSCALE +1.0", "FONTSCALE -1.0",
        "FONTSCALE 1.0 extra", "FONTSCALE reset extra",
    };
    for (size_t i = 0; i < sizeof bad_scale / sizeof bad_scale[0]; i++) {
        sysexec_stub_reset();
        dispatch_reply(bad_scale[i], out, sizeof out);
        CHECK(strcmp(out, "ERR\n") == 0, "%s is rejected (got '%s')\n", bad_scale[i], out);
        CHECK(sysexec_stub_count_argv_calls() == 0, "%s executes nothing\n", bad_scale[i]);
    }
}

static void test_wire_numeric_hardening(void) {
    char out[64];
    char anim_path[] = "/tmp/hapaneld-led-anim-XXXXXX";
    char btn_path[] = "/tmp/hapaneld-led-btn-XXXXXX";
    int anim_fd = mkstemp(anim_path);
    int btn_fd = mkstemp(btn_path);
    CHECK(anim_fd >= 0 && btn_fd >= 0, "LED sysfs fixture files can be created\n");
    if (anim_fd >= 0) close(anim_fd);
    if (btn_fd >= 0) close(btn_fd);

    snprintf(led_anim_fixture, sizeof led_anim_fixture, "%s", anim_path);
    snprintf(led_btn_fixture, sizeof led_btn_fixture, "%s", btn_path);
    led_fixture_enabled = 1;
    led_anim_open_count = 0;
    led_btn_open_count = 0;

    dispatch_reply("RGB 0 128 255", out, sizeof out);
    CHECK(strcmp(out, "OK\n") == 0 && led_anim_open_count == 1,
          "RGB 0 128 255 succeeds and opens the LED sysfs node once (got '%s', opens=%d)\n",
          out, led_anim_open_count);
    static const char *const bad_rgb[] = {
        "RGB 300 0 0", "RGB 0 256 0", "RGB 0 0 -1", "RGB +1 2 3",
        "RGB 01 2 3", "RGB 1 2 3 extra", "RGB 1x 2 3", "RGB 1 2",
    };
    for (size_t i = 0; i < sizeof bad_rgb / sizeof bad_rgb[0]; i++) {
        int before = led_anim_open_count;
        dispatch_reply(bad_rgb[i], out, sizeof out);
        CHECK(strcmp(out, "ERR\n") == 0 && led_anim_open_count == before,
              "%s is rejected without touching LED hardware (got '%s', opens=%d)\n",
              bad_rgb[i], out, led_anim_open_count - before);
    }

    dispatch_reply("BTN 0", out, sizeof out);
    CHECK(strcmp(out, "OK\n") == 0 && led_btn_open_count == 1,
          "BTN 0 succeeds and opens the button-backlight node once (got '%s', opens=%d)\n",
          out, led_btn_open_count);
    dispatch_reply("BTN 255", out, sizeof out);
    CHECK(strcmp(out, "OK\n") == 0 && led_btn_open_count == 2,
          "BTN 255 succeeds (got '%s', opens=%d)\n", out, led_btn_open_count);
    static const char *const bad_btn[] = {
        "BTN 256", "BTN -1", "BTN +5", "BTN 05", "BTN 128 extra", "BTN 128x", "BTN",
    };
    for (size_t i = 0; i < sizeof bad_btn / sizeof bad_btn[0]; i++) {
        int before = led_btn_open_count;
        dispatch_reply(bad_btn[i], out, sizeof out);
        CHECK(strcmp(out, "ERR\n") == 0 && led_btn_open_count == before,
              "%s is rejected without touching button-backlight hardware (got '%s', opens=%d)\n",
              bad_btn[i], out, led_btn_open_count - before);
    }

    led_fixture_enabled = 0;
    led_anim_fixture[0] = '\0';
    led_btn_fixture[0] = '\0';
    unlink(anim_path);
    unlink(btn_path);

    // WATCH grab flag strictly canonical 0 or 1.
    input_init();
    evdev_open_ok = 1;
    evdev_grab_ok = 1;
    evdev_open_count = 0;
    static const char *const bad_watch[] = {
        "WATCH /dev/input/event7 01", "WATCH /dev/input/event7 +1",
        "WATCH /dev/input/event7 -1", "WATCH /dev/input/event7 00",
    };
    for (size_t i = 0; i < sizeof bad_watch / sizeof bad_watch[0]; i++) {
        int before = evdev_open_count;
        dispatch_reply(bad_watch[i], out, sizeof out);
        CHECK(strcmp(out, "ERR\n") == 0 && evdev_open_count == before,
              "%s is rejected without opening evdev (got '%s', opens=%d)\n",
              bad_watch[i], out, evdev_open_count - before);
    }

    // GPIOWATCH pin strictly canonical decimal 0..65535.
    gpio_init();
    gpio_value_open_ok = 1;
    gpio_value_open_count = 0;
    static const char *const bad_gpiowatch[] = {
        "GPIOWATCH 023", "GPIOWATCH +23", "GPIOWATCH 00",
    };
    for (size_t i = 0; i < sizeof bad_gpiowatch / sizeof bad_gpiowatch[0]; i++) {
        int before = gpio_value_open_count;
        dispatch_reply(bad_gpiowatch[i], out, sizeof out);
        CHECK(strcmp(out, "ERR\n") == 0 && gpio_value_open_count == before,
              "%s is rejected without opening GPIO (got '%s', opens=%d)\n",
              bad_gpiowatch[i], out, gpio_value_open_count - before);
    }

    // PERFDUMP BRIDGE <uid> strictly canonical decimal 0..9999999. Use a tmpfile() sink rather than
    // a single-threaded socketpair so a mutant that admits PERFDUMP cannot deadlock on a large /proc
    // snapshot filling the kernel socket buffer before the caller reads.
    static const char *const bad_perfdump[] = {
        "BRIDGE +1", "BRIDGE 01", "BRIDGE -1",
        "BRIDGE  1", "BRIDGE 10000000", "BRIDGE 1 extra",
    };
    for (size_t i = 0; i < sizeof bad_perfdump / sizeof bad_perfdump[0]; i++) {
        FILE *sink = tmpfile();
        CHECK(sink != NULL, "PERFDUMP rejection fixture opens a sink\n");
        if (!sink) continue;
        conn_ctx pctx = { .fd = fileno(sink) };
        cmd_perfdump(&pctx, bad_perfdump[i]);
        rewind(sink);
        size_t n = fread(out, 1, sizeof out - 1, sink);
        out[n] = '\0';
        fclose(sink);
        CHECK(strcmp(out, "ERR\n") == 0, "PERFDUMP %s is rejected (got '%.20s')\n", bad_perfdump[i], out);
    }
}

static void test_parse_u64_u32(void) {
    uint64_t v64 = 99;
    uint32_t v32 = 99;
    CHECK(parse_u64("0", 0, 10, &v64) == 0 && v64 == 0, "parse_u64 accepts bare zero\n");
    CHECK(parse_u64("18446744073709551615", 0, UINT64_MAX, &v64) == 0 && v64 == UINT64_MAX,
          "parse_u64 accepts UINT64_MAX\n");
    CHECK(parse_u32("4294967295", 0, UINT32_MAX, &v32) == 0 && v32 == UINT32_MAX,
          "parse_u32 accepts UINT32_MAX\n");
    static const char *const bad_u64[] = {
        NULL, "", "00", "01", "+1", "-1", " 1", "1 ", "1x", "18446744073709551616",
    };
    for (size_t i = 0; i < sizeof bad_u64 / sizeof bad_u64[0]; i++) {
        CHECK(parse_u64(bad_u64[i], 0, UINT64_MAX, &v64) != 0,
              "parse_u64 rejects malformed input '%s'\n", bad_u64[i] ? bad_u64[i] : "<null>");
    }
    CHECK(parse_u64("9", 10, 20, &v64) != 0, "parse_u64 rejects below minimum\n");
    CHECK(parse_u64("21", 10, 20, &v64) != 0, "parse_u64 rejects above maximum\n");
    CHECK(parse_u64("15", 20, 10, &v64) != 0, "parse_u64 rejects inverted bounds\n");
    CHECK(parse_u64("10", 0, 20, NULL) != 0, "parse_u64 rejects null output\n");
    CHECK(parse_u32("4294967296", 0, UINT32_MAX, &v32) != 0, "parse_u32 rejects UINT32_MAX+1\n");
    CHECK(parse_u32("10", 0, 20, NULL) != 0, "parse_u32 rejects null output\n");
}

static void write_text_file(const char *path, const char *text) {
    int fd = __real_open(path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    CHECK(fd >= 0, "fixture file %s opens\n", path);
    if (fd < 0) return;
    CHECK(__real_write(fd, text, strlen(text)) == (ssize_t)strlen(text), "fixture file %s writes\n", path);
    close(fd);
}

static void read_text_file(const char *path, char *out, size_t cap) {
    out[0] = '\0';
    int fd = __real_open(path, O_RDONLY);
    if (fd < 0) return;
    ssize_t n = __real_read(fd, out, cap - 1);
    close(fd);
    if (n > 0) out[n] = '\0';
}

static void test_screen_and_blset_bounds(void) {
    char root[] = "/tmp/hapaneld-bl-unit-XXXXXX";
    if (!mkdtemp(root)) { CHECK(0, "backlight test root created\n"); return; }
    char dev[256], bl_power[300], brightness[300], max_b[300], actual_b[300];
    snprintf(dev, sizeof dev, "%s/panel0", root);
    CHECK(mkdir(dev, 0700) == 0, "backlight device dir created\n");
    snprintf(bl_power, sizeof bl_power, "%s/bl_power", dev);
    snprintf(brightness, sizeof brightness, "%s/brightness", dev);
    snprintf(max_b, sizeof max_b, "%s/max_brightness", dev);
    snprintf(actual_b, sizeof actual_b, "%s/actual_brightness", dev);
    write_text_file(bl_power, "4\n");
    write_text_file(brightness, "50\n");
    write_text_file(max_b, "255\n");
    write_text_file(actual_b, "50\n");

    CHECK(setenv("HAPANELD_BACKLIGHT_DIR", root, 1) == 0, "HAPANELD_BACKLIGHT_DIR set\n");
    screen_init();

    char out[64], node[32];
    dispatch_reply("SCREEN ON", out, sizeof out);
    read_text_file(bl_power, node, sizeof node);
    CHECK(strcmp(out, "OK\n") == 0 && strcmp(node, "0\n") == 0,
          "SCREEN ON unblanks bl_power to 0 (reply='%s' node='%s')\n", out, node);

    dispatch_reply("SCREEN OFF", out, sizeof out);
    read_text_file(bl_power, node, sizeof node);
    CHECK(strcmp(out, "OK\n") == 0 && strcmp(node, "4\n") == 0,
          "SCREEN OFF powers down bl_power to 4 (reply='%s' node='%s')\n", out, node);

    static const char *const bad_screen[] = {
        "SCREEN", "SCREEN off", "SCREEN on", "SCREEN xyzzy", "SCREEN ON extra", "SCREEN OFF extra",
    };
    for (size_t i = 0; i < sizeof bad_screen / sizeof bad_screen[0]; i++) {
        write_text_file(bl_power, "4\n");
        dispatch_reply(bad_screen[i], out, sizeof out);
        read_text_file(bl_power, node, sizeof node);
        CHECK(strcmp(out, "ERR\n") == 0 && strcmp(node, "4\n") == 0,
              "%s is rejected without altering bl_power (reply='%s' node='%s')\n",
              bad_screen[i], out, node);
    }

    write_text_file(brightness, "");
    dispatch_reply("BLSET 0", out, sizeof out);
    read_text_file(brightness, node, sizeof node);
    CHECK(strcmp(out, "OK\n") == 0 && strcmp(node, "0\n") == 0,
          "BLSET 0 writes 0 (reply='%s' node='%s')\n", out, node);

    write_text_file(brightness, "");
    dispatch_reply("BLSET 128", out, sizeof out);
    read_text_file(brightness, node, sizeof node);
    CHECK(strcmp(out, "OK\n") == 0 && strcmp(node, "128\n") == 0,
          "BLSET 128 writes 128 (reply='%s' node='%s')\n", out, node);

    write_text_file(brightness, "");
    dispatch_reply("BLSET 300", out, sizeof out);
    read_text_file(brightness, node, sizeof node);
    CHECK(strcmp(out, "OK\n") == 0 && strcmp(node, "255\n") == 0,
          "BLSET 300 clamps to max_brightness 255 (reply='%s' node='%s')\n", out, node);

    static const char *const bad_blset[] = {
        "BLSET", "BLSET -1", "BLSET +1", "BLSET 01", "BLSET 128 extra", "BLSET 128x", "BLSET 1000001",
    };
    for (size_t i = 0; i < sizeof bad_blset / sizeof bad_blset[0]; i++) {
        write_text_file(brightness, "77\n");
        dispatch_reply(bad_blset[i], out, sizeof out);
        read_text_file(brightness, node, sizeof node);
        CHECK(strcmp(out, "ERR\n") == 0 && strcmp(node, "77\n") == 0,
              "%s is rejected without altering brightness (reply='%s' node='%s')\n",
              bad_blset[i], out, node);
    }

    unsetenv("HAPANELD_BACKLIGHT_DIR");
    screen_init();
    unlink(bl_power); unlink(brightness); unlink(max_b); unlink(actual_b);
    rmdir(dev); rmdir(root);
}

static void test_part4_overflow_and_bounds(void) {
    // (perf.c): 64-bit unsigned jiffies handle sums above INT64_MAX cleanly and reject u64 wrap.
    uint64_t j = 0, rss = 0;
    const char *above_i64 =
        "8 (p) S 1 2 3 4 5 6 7 8 9 10 9223372036854775807 1 0 0 20 0 1 0 999 123456 42\n";
    CHECK(stat_process_metrics(above_i64, NULL, 0, &j, &rss) == 0 &&
          j == 9223372036854775808ULL && rss == 42ULL,
          "stat_process_metrics handles utime+stime above INT64_MAX without signed overflow\n");
    CHECK(stat_jiffies(above_i64, NULL, 0) == -1,
          "stat_jiffies returns -1 when total exceeds LONG_MAX\n");

    const char *u64_wrap =
        "8 (p) S 1 2 3 4 5 6 7 8 9 10 18446744073709551615 1 0 0 20 0 1 0 999 123456 42\n";
    CHECK(stat_process_metrics(u64_wrap, NULL, 0, &j, &rss) == -1,
          "stat_process_metrics rejects uint64_t jiffies overflow\n");

    const char *bad_tok =
        "8 (p) S 1 2 3 4 5 6 7 8 9 10 100x 1 0 0 20 0 1 0 999 123456 42\n";
    CHECK(stat_process_metrics(bad_tok, NULL, 0, &j, &rss) == -1,
          "stat_process_metrics rejects non-numeric utime token\n");

    // Part 4 P4-2 (cht8305.c): milli_to_centi rounds LONG_MAX and LONG_MIN without signed overflow.
    long t = 0, h = 0;
    long want_max = (LONG_MAX / 10L) + ((LONG_MAX % 10L) >= 5L ? 1L : 0L);
    long want_min = (LONG_MIN / 10L) + ((LONG_MIN % 10L) <= -5L ? -1L : 0L);
    CHECK(cht8305_test_resolve_direct(1, LONG_MAX, 1, LONG_MIN, &t, &h) &&
          t == want_max && h == want_min,
          "cht8305 milli_to_centi handles LONG_MAX and LONG_MIN without signed overflow\n");
}
