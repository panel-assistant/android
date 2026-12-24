#!/usr/bin/env python3
"""Deterministic, provider-neutral catalogue validation and translation-batch export."""

from __future__ import annotations

import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
from typing import Any
import unicodedata

SCHEMA = 1
SOURCE_ROOT_KEYS = {"schema", "locale", "sourceRevision", "strings"}
SOURCE_RECORD_KEYS = {
    "text", "sourceHash", "surface", "context", "risk", "siblings",
    "placeholders", "frozen", "softMaxChars", "hardMaxChars",
}
TARGET_ROOT_KEYS = {"schema", "locale", "sourceRevision", "strings"}
TARGET_RECORD_KEYS = {"text", "sourceHash", "state"}
CANDIDATE_ROOT_KEYS = {
    "schema", "targetLocale", "sourceRevision", "sourceCatalogueHash", "translations",
}
CANDIDATE_RECORD_KEYS = {"key", "translation"}
LOCALES = {
    "de", "fr", "it", "es", "zh-Hans", "nl", "pl", "uk", "cs", "pt-BR",
    "sv", "da", "pt-PT", "nb", "ro", "hu", "zh-Hant", "fi",
}
SOURCE_SURFACES = {
    "settings", "shell", "dashboard", "configure", "setup", "profiles", "entities", "install", "logs",
    "fleet", "api",
}
STATES = {"english-fallback", "machine-draft", "machine-cross-checked", "community-corrected"}
KEY_RE = re.compile(r"[a-z0-9][a-z0-9._-]*\Z")
SHA_RE = re.compile(r"[0-9a-f]{64}\Z")
REV_RE = re.compile(r"[0-9a-f]{40}\Z")
PLACEHOLDER_RE = re.compile(r"%(?:\d+\$)?[a-zA-Z]|\{[a-zA-Z_][a-zA-Z0-9_]*\}")
LATIN_RE = re.compile(r"[A-Za-z\u00c0-\u024f]")
HAN_RE = re.compile(r"[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff]")
UKRAINIAN_CYRILLIC_RE = re.compile(r"[\u0410-\u044f\u0490\u0491\u0404\u0454\u0406\u0456\u0407\u0457]")
RUSSIA_OR_RUSSIAN_CYRILLIC_RE = re.compile(
    r"(?<!\w)(?:росси|росі|русск)[\u0400-\u04ff]*(?!\w)",
    re.IGNORECASE,
)
ENGLISH_WORD_RE = re.compile(r"[A-Za-z][A-Za-z'-]{2,}")
TARGET_SCRIPT_POLICIES = {
    "de": "latin",
    "es": "latin",
    "fr": "latin",
    "it": "latin",
    "zh-Hans": "han",
    "nl": "latin",
    "pl": "latin",
    "uk": "ukrainian-cyrillic",
    "cs": "latin",
    "pt-BR": "latin",
    "sv": "latin",
    "da": "latin",
    "pt-PT": "latin",
    "nb": "latin",
    "ro": "latin",
    "hu": "latin",
    "zh-Hant": "han",
    "fi": "latin",
}
# A locale remains unsupported until it is present in LOCALES and has a catalogue. These
# requirements reserve script policies for later locales so extending LOCALES cannot silently
# inherit a nearby language's policy or select a convenient but incorrect policy.
REQUIRED_TARGET_SCRIPT_POLICIES = {
    "uk": "ukrainian-cyrillic",
    "zh-Hant": "han",
}
UKRAINIAN_ALPHABETIC_CHARACTERS = frozenset(
    "абвгґдеєжзиіїйклмнопрстуфхцчшщьюя"
    "АБВГҐДЕЄЖЗИІЇЙКЛМНОПРСТУФХЦЧШЩЬЮЯ"
    "ʼ"
)
REQUIRED_FROZEN_LITERALS = ("Home Assistant", "dB")
RENDERABLE_STATES = {"machine-cross-checked", "community-corrected"}
# The original machine-preview locales also show a current machine-draft record instead of falling
# back to English.
EARLY_ACCESS_LOCALES = {"nl", "pl", "uk", "cs", "pt-BR"}


def renders(locale: str, record: dict[str, Any], source_record: dict[str, Any] | None) -> bool:
    """Whether the app shows this translation; every other key of the locale is shown in English."""
    return (
        source_record is not None
        and record["sourceHash"] == source_record["sourceHash"]
        and (
            record["state"] in RENDERABLE_STATES
            or (locale in EARLY_ACCESS_LOCALES and record["state"] == "machine-draft")
        )
    )


def held_for_review(locale: str, record: dict[str, Any], source_record: dict[str, Any]) -> bool:
    """Early-access locales hold a consequential string at English until it has been reviewed."""
    return (
        locale in EARLY_ACCESS_LOCALES
        and source_record["risk"] == "consequential"
        and record["state"] == "english-fallback"
    )

MAX_TARGET_TEXT_CHARS = 16_384
MAX_TARGET_TEXT_BYTES = MAX_TARGET_TEXT_CHARS * 4
MAX_REPLACEMENT_FILE_BYTES = MAX_TARGET_TEXT_BYTES + 2
TARGET_PARAGRAPH_COUNTS = {
    "configure.zigbee.join_confirm": 3,
}
TARGET_NEWLINE_RUNS = {
    "profiles.modal.delete_detail": (1, 2),
}
UNCHANGED_TARGET_EXCEPTIONS = {
    ("nb", "profiles.severity.info"): "info",
    ("nb", "configure.enum.presence_mode.hybrid"): "Hybrid",
    ("nb", "configure.enum.voice_sensitivity.normal"): "Normal",
    ("nb", "configure.gestures.action.assist"): "Start Assist",
    ("nb", "configure.gestures.group.panel"): "Panel",
    ("da", "dashboard.responsiveness.tap_percentiles"): "~p50 {p50} ms · ~p95 {p95} ms",
    ("da", "dashboard.support_report.confirm"): "Send",
    ("nb", "configure.group.system"): "System",
    ("nb", "configure.option.auto"): "auto",
    ("nb", "configure.option.auto_detail"): "auto ({value})",
    ("fi", "shell.runtime.duration_minutes"): "{count} min",
    ("fi", "shell.runtime.duration_seconds"): "{count} s",
    ("ro", "install.radio.efr32"): "Radio EFR32",
    ("ro", "shell.runtime.duration_minutes"): "{count} min",
    ("ro", "shell.runtime.duration_seconds"): "{count} s",
    ("da", "dashboard.action.stop"): "Stop",
    ("da", "dashboard.camera.label.bitrate"): "Bitrate",
    ("da", "dashboard.camera.label.session"): "Session",
    ("da", "dashboard.capability.root_su"): "Root (su)",
    ("da", "dashboard.common.live"): "· live",
    ("da", "dashboard.fact.firmware"): "Firmware",
    ("da", "dashboard.fact.ha_companion"): "Home Assistant Companion",
    ("da", "dashboard.fact.model"): "Model",
    ("da", "dashboard.fact.platform"): "Platform",
    ("da", "install.shared.version"): "Version",
    ("da", "settings.camera_kbps.label"): "Bitrate (kbps)",
    ("da", "settings.dashboard_zoom.label"): "Zoom (%)",
    ("da", "settings.model.label"): "Model",
    ("nb", "api.action.send"): "Send {method}",
    ("nb", "dashboard.responsiveness.tap_percentiles"): "~p50 {p50} ms · ~p95 {p95} ms",
    ("nb", "shell.runtime.duration_minutes"): "{count} min",
    ("nb", "shell.runtime.duration_seconds"): "{count} s",
    ("pt-PT", "dashboard.capability.root_su"): "Root (su)",
    ("pt-PT", "dashboard.fact.firmware"): "Firmware",
    ("pt-PT", "dashboard.fact.ha_companion"): "Home Assistant Companion",
    ("pt-PT", "dashboard.fact.local_ip"): "IP local",
    ("pt-PT", "dashboard.fact.local_ipv6"): "IPv6 local",
    ("pt-PT", "dashboard.live.volume"): "Volume",
    ("pt-PT", "dashboard.responsiveness.tap_percentiles"): "~p50 {p50} ms · ~p95 {p95} ms",
    ("pt-PT", "dashboard.sensors.volume"): "Volume",
    ("pt-PT", "shell.menu.label"): "Menu",
    ("pt-PT", "shell.runtime.duration_minutes"): "{count} min",
    ("pt-PT", "shell.runtime.duration_seconds"): "{count} s",
    ("sv", "dashboard.capability.root_su"): "Root (su)",
    ("sv", "dashboard.fact.firmware"): "Firmware",
    ("sv", "dashboard.fact.ha_companion"): "Home Assistant Companion",
    ("sv", "dashboard.runtime.database.schema"): "schema {version}",
    ("sv", "install.shared.version"): "Version",
    ("sv", "profiles.severity.info"): "info",
    ("sv", "setup.progress.server"): "Server",
    ("ro", "configure.gestures.group.media"): "Media",
    ("fi", "dashboard.camera.frame_rate.of_requested"): "{delivered} / {requested} fps",
    ("fi", "dashboard.responsiveness.tap_percentiles"): "~p50 {p50} ms · ~p95 {p95} ms",
    ("pt-PT", "profiles.catalog.option.local"): "{name} · Local · {revision}",
    ("pt-PT", "profiles.maturity.experimental"): "experimental",
    ("pt-PT", "profiles.origin.local"): "Local",
    ("pt-PT", "profiles.report.hardware"): "Hardware",
    ("pt-PT", "configure.duration.hours_minutes"): "{hours} h {minutes} min",
    ("pt-PT", "configure.duration.minutes"): "{count} min",
    ("nb", "configure.duration.minutes"): "{count} min",
    ("da", "configure.voice.download_button"): "Download",
    ("hu", "dashboard.capability.root_su"): "Root (su)",
    ("hu", "dashboard.fact.firmware"): "Firmware",
    ("hu", "dashboard.fact.ha_companion"): "Home Assistant Companion",
    ("hu", "dashboard.fact.platform"): "Platform",
    ("hu", "dashboard.fact.system_webview"): "System WebView",
    ("ro", "dashboard.capability.root_su"): "Root (su)",
    ("ro", "dashboard.fact.firmware"): "Firmware",
    ("ro", "dashboard.fact.ha_companion"): "Home Assistant Companion",
    ("ro", "dashboard.fact.http_port"): "Port HTTP",
    ("ro", "dashboard.fact.local_ip"): "IP local",
    ("ro", "dashboard.fact.local_ipv6"): "IPv6 local",
    ("ro", "dashboard.fact.model"): "Model",
    ("ro", "dashboard.fact.system_webview"): "System WebView",
    ("da", "install.backup.dynamic.preview_panel"): "Panel",
    ("hu", "install.backup.dynamic.preview_panel"): "Panel",
    ("nb", "dashboard.capability.root_su"): "Root (su)",
    ("nb", "dashboard.fact.ha_companion"): "Home Assistant Companion",
    ("nb", "install.backup.dynamic.preview_panel"): "Panel",
    ("pt-PT", "configure.enum.cpu_governor.auto"): "Auto",
    ("pt-PT", "configure.enum.presence_mode.manual"): "Manual",
    ("pt-PT", "configure.enum.voice_sensitivity.normal"): "Normal",
    ("pt-PT", "configure.gestures.group.scripts"): "Scripts",
    ("pt-PT", "configure.option.auto"): "auto",
    ("pt-PT", "configure.option.auto_detail"): "auto ({value})",
    ("sv", "dashboard.camera.label.session"): "Session",
    ("sv", "dashboard.responsiveness.tap_percentiles"): "~p50 {p50} ms · ~p95 {p95} ms",
    ("sv", "install.backup.dynamic.preview_panel"): "Panel",
    ("sv", "settings.dashboard_zoom.label"): "Zoom (%)",
    ("da", "configure.gestures.action.assist"): "Start Assist",
    ("da", "configure.gestures.action.assist_stop"): "Stop Assist",
    ("da", "configure.gestures.group.navigation"): "Navigation",
    ("da", "configure.gestures.group.panel"): "Panel",
    ("da", "configure.gestures.group.scripts"): "Scripts",
    ("da", "configure.duration.minutes"): "{count} min",
    ("da", "configure.enum.presence_mode.hybrid"): "Hybrid",
    ("da", "configure.enum.voice_sensitivity.normal"): "Normal",
    ("da", "configure.group.system"): "System",
    ("da", "profiles.reference.default"): "Reference",
    ("da", "profiles.report.hardware"): "Hardware",
    ("da", "profiles.severity.info"): "info",
    ("sv", "dashboard.top_processes.process"): "Process",
    ("sv", "dashboard.value.auto_detail"): "auto ({value})",
    ("fi", "configure.duration.hours_minutes"): "{hours} h {minutes} min",
    ("fi", "configure.duration.minutes"): "{count} min",
    ("fi", "configure.gestures.group.media"): "Media",
    ("fi", "dashboard.capability.root_su"): "Root (su)",
    ("fi", "dashboard.fact.ha_companion"): "Home Assistant Companion",
    ("hu", "configure.gestures.group.panel"): "Panel",
    ("hu", "setup.identity.panel_id.label"): "Panel ID",
    ("nb", "settings.camera_kbps.label"): "Bitrate (kbps)",
    ("nb", "settings.dashboard_zoom.label"): "Zoom (%)",
    ("da", "configure.voice.wake_clips.stop_link"): "Stop",
    ("pt-PT", "settings.bluetooth_proxy.label"): "Proxy Bluetooth",
    ("pt-PT", "settings.dashboard_zoom.label"): "Zoom (%)",
    ("pt-PT", "settings.zigbee_router.label"): "Router Zigbee",
    ("ro", "setup.dashboard.panel.home"): "Overview",
    ("ro", "setup.progress.server"): "Server",
    ("sv", "configure.gestures.group.media"): "Media",
    ("sv", "configure.gestures.group.panel"): "Panel",
    ("sv", "configure.duration.minutes"): "{count} min",
    ("sv", "configure.enum.presence_mode.hybrid"): "Hybrid",
    ("sv", "configure.enum.voice_sensitivity.normal"): "Normal",
    ("sv", "configure.group.system"): "System",
    ("da", "api.action.send"): "Send {method}",
    ("da", "setup.progress.server"): "Server",
    ("da", "shell.menu.label"): "Menu",
    ("da", "shell.runtime.duration_minutes"): "{count} min",
    ("da", "shell.runtime.duration_seconds"): "{count} s",
    ("nb", "setup.progress.server"): "Server",
    ("sv", "shell.runtime.duration_minutes"): "{count} min",
    ("sv", "shell.runtime.duration_seconds"): "{count} s",
    ("es", "settings.bluetooth_proxy.label"): "Proxy Bluetooth",
    ("fr", "settings.bluetooth_proxy.label"): "Proxy Bluetooth",
    ("it", "settings.bluetooth_proxy.label"): "Proxy Bluetooth",
    ("pl", "settings.bluetooth_proxy.label"): "Proxy Bluetooth",
    ("pt-BR", "settings.bluetooth_proxy.label"): "Proxy Bluetooth",
    ("pt-BR", "dashboard.fact.ha_companion"): "Home Assistant Companion",
    ("pt-BR", "dashboard.live.volume"): "Volume",
    ("pt-BR", "profiles.catalog.option.local"): "{name} · Local · {revision}",
    ("pt-BR", "profiles.maturity.experimental"): "experimental",
    ("pt-BR", "profiles.origin.local"): "Local",
    ("pt-BR", "profiles.report.hardware"): "Hardware",
    ("pt-BR", "settings.dashboard_zoom.label"): "Zoom (%)",
    ("pt-BR", "setup.progress.dashboard"): "Dashboard",
    ("pt-BR", "shell.menu.label"): "Menu",
    ("pt-BR", "shell.nav.logs"): "Logs",
    ("pt-BR", "shell.runtime.duration_minutes"): "{count} min",
    ("pt-BR", "shell.runtime.duration_seconds"): "{count} s",
    ("pt-BR", "configure.duration.hours_minutes"): "{hours} h {minutes} min",
    ("pt-BR", "configure.duration.minutes"): "{count} min",
    ("pt-BR", "configure.enum.voice_sensitivity.normal"): "Normal",
    ("pt-BR", "dashboard.fact.firmware"): "Firmware",
    ("pt-BR", "dashboard.responsiveness.tap_percentiles"): "~p50 {p50} ms · ~p95 {p95} ms",
    ("pt-BR", "dashboard.sensors.volume"): "Volume",
    ("cs", "dashboard.fact.ha_companion"): "Home Assistant Companion",
    ('cs', 'configure.duration.hours_minutes'): '{hours} h {minutes} min',
    ('cs', 'configure.duration.minutes'): '{count} min',
    ('cs', 'configure.enum.cpu_governor.auto'): 'Auto',
    ('cs', 'configure.option.auto'): 'auto',
    ('cs', 'configure.option.auto_detail'): 'auto ({value})',
    ('cs', 'configure.voice.import_button'): 'Import',
    ('cs', 'dashboard.capability.root_su'): 'Root (su)',
    ('cs', 'dashboard.fact.firmware'): 'Firmware',
    ('cs', 'dashboard.fact.http_port'): 'HTTP port',
    ('cs', 'dashboard.fact.model'): 'Model',
    ('cs', 'dashboard.performance.clock_max'): '/ {gigahertz} GHz max',
    ('cs', 'dashboard.responsiveness.tap_percentiles'): '~p50 {p50} ms · ~p95 {p95} ms',
    ('cs', 'dashboard.value.auto_detail'): 'auto ({value})',
    ('cs', 'entities.row.option.auto'): 'Auto',
    ('cs', 'install.backup.dynamic.preview_panel'): 'Panel',
    ('cs', 'profiles.action.import'): 'Import',
    ('cs', 'profiles.editor.codemirror.regexp'): 'regexp',
    ('cs', 'profiles.report.hardware'): 'Hardware',
    ('cs', 'profiles.severity.info'): 'info',
    ('cs', 'settings.model.label'): 'Model',
    ('cs', 'settings.zigbee_router.label'): 'Zigbee router',
    ('cs', 'setup.progress.server'): 'Server',
    ('cs', 'shell.runtime.duration_minutes'): '{count} min',
    ('cs', 'shell.runtime.duration_seconds'): '{count} s',
    ("de", "dashboard.fact.ha_companion"): "Home Assistant Companion",
    ("de", "configure.enum.voice_sensitivity.normal"): "Normal",
    ("de", "configure.group.dashboard"): "Dashboard",
    ("de", "configure.group.system"): "System",
    ("de", "dashboard.camera.label.bitrate"): "Bitrate",
    ("de", "dashboard.camera.label.encoder"): "Encoder",
    ("de", "dashboard.card.screenshot"): "Screenshot",
    ("de", "dashboard.controls.dashboard"): "Dashboard",
    ("de", "dashboard.controls.launcher"): "Launcher",
    ("de", "dashboard.fact.display"): "Display",
    ("de", "dashboard.fact.firmware"): "Firmware",
    ("de", "dashboard.responsiveness.tap_percentiles"): "~p50 {p50} ms · ~p95 {p95} ms",
    ("de", "dashboard.runtime.database.schema"): "Schema {version}",
    ("de", "entities.dynamic.default_dashboard"): "Dashboard",
    ("de", "entities.issue.default_dashboard"): "Dashboard",
    ("de", "profiles.action.rollback"): "Rollback",
    ("de", "setup.progress.name"): "Name",
    ("de", "setup.progress.dashboard"): "Dashboard",
    ("de", "setup.progress.server"): "Server",
    ("de", "shell.nav.dashboard"): "Dashboard",
    ("es", "dashboard.fact.ha_companion"): "Home Assistant Companion",
    ("es", "configure.enum.voice_sensitivity.normal"): "Normal",
    ("es", "shell.runtime.duration_minutes"): "{count} min",
    ("es", "shell.runtime.duration_seconds"): "{count} s",
    ("fr", "dashboard.fact.ha_companion"): "Home Assistant Companion",
    ("fr", "entities.dynamic.source"): "Source",
    ("fr", "entities.issue.source"): "Source",
    ("fr", "entities.row.option.auto"): "Auto",
    ("fr", "install.shared.version"): "Version",
    ("fr", "setup.dashboard.panel.maintenance"): "Maintenance",
    ("fr", "profiles.editor.codemirror.diagnostics"): "Diagnostics",
    ("fr", "profiles.section.validation"): "Validation",
    ("fr", "shell.runtime.duration_minutes"): "{count} min",
    ("fr", "shell.runtime.duration_seconds"): "{count} s",
    ("fr", "configure.descriptions"): "Descriptions",
    ("fr", "settings.dashboard_zoom.label"): "Zoom (%)",
    ("it", "dashboard.fact.ha_companion"): "Home Assistant Companion",
    ("it", "configure.duration.minutes"): "{count} min",
    ("it", "configure.group.dashboard"): "Dashboard",
    ("it", "configure.option.auto_detail"): "auto ({value})",
    ("it", "dashboard.camera.label.bitrate"): "Bitrate",
    ("it", "dashboard.camera.label.encoder"): "Encoder",
    ("it", "dashboard.camera.watchers.one"): "{count} client",
    ("it", "dashboard.capability.root_su"): "Root (su)",
    ("it", "dashboard.card.screenshot"): "Screenshot",
    ("it", "dashboard.controls.dashboard"): "Dashboard",
    ("it", "dashboard.controls.launcher"): "Launcher",
    ("it", "dashboard.fact.firmware"): "Firmware",
    ("it", "profiles.report.hardware"): "Hardware",
    ("it", "dashboard.live.volume"): "Volume",
    ("it", "dashboard.responsiveness.tap_percentiles"): "~p50 {p50} ms · ~p95 {p95} ms",
    ("it", "dashboard.runtime.database.schema"): "schema {version}",
    ("it", "dashboard.sensors.volume"): "Volume",
    ("it", "dashboard.value.auto_detail"): "auto ({value})",
    ("it", "entities.dynamic.default_dashboard"): "Dashboard",
    ("it", "entities.issue.default_dashboard"): "Dashboard",
    ("it", "shell.nav.dashboard"): "Dashboard",
    ("it", "settings.camera_kbps.label"): "Bitrate (kbps)",
    ("it", "settings.dashboard_zoom.label"): "Zoom (%)",
    ("it", "settings.zigbee_router.label"): "Router Zigbee",
    ("it", "shell.runtime.duration_minutes"): "{count} min",
    ("it", "shell.runtime.duration_seconds"): "{count} s",
    ("it", "setup.progress.server"): "Server",
    ("nl", "dashboard.fact.ha_companion"): "Home Assistant Companion",
    ("nl", "configure.auto_sleep.value.live"): "Live",
    ("nl", "configure.duration.hours_minutes"): "{hours} h {minutes} min",
    ("nl", "configure.duration.minutes"): "{count} min",
    ("nl", "configure.enum.cpu_governor.auto"): "Auto",
    ("nl", "configure.enum.navbar_mode.native"): "Native",
    ("nl", "configure.group.camera"): "Camera",
    ("nl", "configure.group.dashboard"): "Dashboard",
    ("nl", "configure.option.auto"): "auto",
    ("nl", "configure.option.auto_detail"): "auto ({value})",
    ("nl", "dashboard.action.stop"): "Stop",
    ("nl", "dashboard.camera.label.camera"): "Camera",
    ("nl", "dashboard.camera.label.encoder"): "Encoder",
    ("nl", "dashboard.camera.session.open"): "open",
    ("nl", "dashboard.camera.watchers.other"): "{count} clients",
    ("nl", "dashboard.camera.watchers.one"): "{count} client",
    ("nl", "dashboard.camera.watchers.streaming"): "{watching}, {count} streaming",
    ("nl", "dashboard.capability.root_su"): "Root (su)",
    ("nl", "dashboard.card.screenshot"): "Screenshot",
    ("nl", "dashboard.common.live"): "· live",
    ("nl", "dashboard.controls.dashboard"): "Dashboard",
    ("nl", "dashboard.controls.launcher"): "Launcher",
    ("nl", "dashboard.fact.camera"): "Camera",
    ("nl", "dashboard.fact.firmware"): "Firmware",
    ("nl", "dashboard.fact.model"): "Model",
    ("nl", "dashboard.fact.platform"): "Platform",
    ("nl", "dashboard.live.volume"): "Volume",
    ("nl", "dashboard.noisy.payload"): "Payload",
    ("nl", "dashboard.performance.clock_max"): "/ {gigahertz} GHz max",
    ("nl", "dashboard.responsiveness.heap_churn"): "· heap/OOM churn",
    ("nl", "dashboard.responsiveness.tap_percentiles"): "~p50 {p50} ms · ~p95 {p95} ms",
    ("nl", "dashboard.runtime.database.schema"): "schema {version}",
    ("nl", "dashboard.sensors.volume"): "Volume",
    ("nl", "dashboard.value.auto_detail"): "auto ({value})",
    ("nl", "entities.dynamic.default_dashboard"): "Dashboard",
    ("nl", "entities.issue.default_dashboard"): "Dashboard",
    ("nl", "entities.row.option.auto"): "Auto",
    ("nl", "install.display.reset"): "Reset",
    ("nl", "install.presentation.version_downgrade"): "Downgrade",
    ("nl", "install.presentation.version_upgrade"): "Upgrade",
    ("nl", "install.radio.efr32"): "EFR32 radio",
    ("nl", "install.tame.tag.overlay"): "overlay",
    ("nl", "profiles.action.fork"): "Fork",
    ("nl", "profiles.editor.codemirror.regexp"): "regexp",
    ("nl", "profiles.report.hardware"): "Hardware",
    ("nl", "profiles.severity.info"): "info",
    ("nl", "settings.camera_enabled.label"): "Camera",
    ("nl", "settings.dashboard_zoom.label"): "Zoom (%)",
    ("nl", "settings.model.label"): "Model",
    ("nl", "setup.progress.dashboard"): "Dashboard",
    ("nl", "setup.progress.server"): "Server",
    ("nl", "shell.menu.label"): "Menu",
    ("nl", "shell.nav.dashboard"): "Dashboard",
    ("nl", "shell.nav.logs"): "Logs",
    ("nl", "shell.runtime.duration_minutes"): "{count} min",
    ("nl", "shell.runtime.duration_seconds"): "{count} s",
    ("pl", "configure.duration.hours_minutes"): "{hours} h {minutes} min",
    ("pl", "configure.duration.minutes"): "{count} min",
    ("pl", "configure.enum.cpu_governor.auto"): "Auto",
    ("pl", "configure.group.system"): "System",
    ("pl", "configure.option.auto"): "auto",
    ("pl", "configure.option.auto_detail"): "auto ({value})",
    ("pl", "dashboard.capability.root_su"): "Root (su)",
    ("pl", "dashboard.controls.launcher"): "Launcher",
    ("pl", "dashboard.fact.model"): "Model",
    ("pl", "dashboard.performance.clock_max"): "/ {gigahertz} GHz max",
    ("pl", "dashboard.responsiveness.tap_percentiles"): "~p50 {p50} ms · ~p95 {p95} ms",
    ("pl", "dashboard.value.auto_detail"): "auto ({value})",
    ("pl", "entities.row.option.auto"): "Auto",
    ("pl", "install.backup.dynamic.preview_panel"): "Panel",
    ("pl", "profiles.editor.codemirror.regexp"): "regexp",
    ("pl", "profiles.severity.info"): "info",
    ("pl", "settings.model.label"): "Model",
    ("pl", "shell.menu.label"): "Menu",
    ("pl", "shell.runtime.duration_minutes"): "{count} min",
    ("pl", "shell.runtime.duration_seconds"): "{count} s",
}
TARGET_LITERAL_EXCEPTIONS = {
    ("da", "install.presentation.status_no_renderer"): ("ℹ",),
    ("nb", "install.presentation.status_no_renderer"): ("ℹ",),
    ("pt-PT", "install.presentation.status_no_renderer"): ("ℹ",),
    ("sv", "install.presentation.status_no_renderer"): ("ℹ",),
    ("zh-Hant", "install.status.companion_url_missing.one"): ("Missing 'Host' header",),
    ("zh-Hant", "install.status.companion_url_missing.other"): ("Missing 'Host' header",),
    ("pt-PT", "configure.auto_sleep.interval_count"): ("n.º",),
    ("zh-Hant", "settings.dashboard_fullscreen.summary"): ("Android",),
    ("zh-Hant", "settings.humidity.summary"): ("Android",),
    ("zh-Hant", "settings.temperature.summary"): ("Android",),
    ("zh-Hant", "settings.voice_audio_source.summary"): ("Android",),
    ("zh-Hant", "configure.system.central.adb_keep_off_network_adb"): ("ADB",),
    ("zh-Hant", "configure.voice.tuning.last_heard"): ("Assist",),
    ("zh-Hant", "dashboard.inspect.running"): ("Remote Target", "inspect"),
    ("zh-Hant", "configure.voice.tuning.last_heard_nothing"): ("Assist",),
    ("zh-Hant", "install.backup.dynamic.restore_confirm"): ("Companion",),
    ("zh-Hant", "install.backup.restore.description.with_companion"): ("Companion",),
    ("zh-Hant", "install.apk.dynamic.paste_url"): ("https://",),
    ("zh-Hant", "install.apk_status.invalid_url"): ("https://",),
    ("zh-Hant", "install.presentation.status_no_renderer"): ("ℹ",),
    ("zh-Hant", "install.presentation.status_zigbee_legacy_watchdog"): ("LD_LIBRARY_PATH",),
    ("fi", "install.presentation.status_no_renderer"): ("ℹ",),
    ("uk", "configure.voice.tuning.last_heard"): ("Assist",),
    ("uk", "configure.voice.tuning.last_heard_nothing"): ("Assist",),
    ("zh-Hans", "configure.voice.tuning.last_heard"): ("Assist",),
    ("zh-Hans", "configure.voice.tuning.last_heard_nothing"): ("Assist",),
    ("uk", "install.warning.no_renderer.install_companion"): ("Companion",),
    ("uk", "install.presentation.restore_companion_helper_required"): ("Companion",),
    ("uk", "install.presentation.companion_unsupported_package"): ("Companion",),
    ("uk", "install.presentation.companion_rollback_failed"): ("Companion",),
    ("uk", "install.presentation.companion_payload_invalid"): ("Companion",),
    ("uk", "install.presentation.companion_marker_failed"): ("Companion",),
    ("uk", "install.presentation.companion_helper_unavailable"): ("Companion",),
    ("uk", "install.presentation.companion_helper_busy"): ("Companion",),
    ("uk", "install.presentation.backup_companion_too_large"): ("Companion",),
    ("uk", "install.companion.urls_repaired.other"): ("Companion",),
    ("uk", "install.companion.urls_repaired.one"): ("Companion",),
    ("uk", "install.companion.error.helper_unavailable"): ("Companion",),
    ("uk", "install.companion.error.helper_busy"): ("Companion",),
    ("uk", "install.backup.restore.description.with_companion"): ("Companion",),
    ("uk", "install.backup.dynamic.preview_companion"): ("Companion",),
    ("uk", "install.backup.companion.include_login"): ("Companion",),
    ("uk", "dashboard.fact.ha_companion"): ("Companion",),
    ("pt-BR", "install.presentation.status_no_renderer"): ("ℹ",),
    ('cs', 'install.presentation.status_no_renderer'): ('ℹ',),
    ("uk", "shell.runtime.ha_lifecycle.reason_core_update"): ("Core",),
    ("de", "install.presentation.status_no_renderer"): ("ℹ",),
    ("es", "install.presentation.status_no_renderer"): ("ℹ",),
    ("fr", "install.presentation.status_no_renderer"): ("ℹ",),
    ("it", "install.presentation.status_no_renderer"): ("ℹ",),
    ("nl", "install.presentation.status_no_renderer"): ("ℹ",),
    ("pl", "install.presentation.status_no_renderer"): ("ℹ",),
    ("uk", "install.apk.dynamic.paste_url"): ("https://",),
    ("uk", "install.apk_status.invalid_url"): ("https://",),
    ("uk", "install.presentation.status_zigbee_legacy_watchdog"): ("LD_LIBRARY_PATH",),
    ("uk", "settings.kiosk_lock.help"): ("root",),
    ("uk", "configure.oauth.enter_url"): ("URL",),
    ("uk", "configure.oauth.valid_url_first"): ("URL",),
    ("uk", "configure.proximity.detail.local"): ("Touch-to-wake",),
    ("uk", "configure.proximity.message.test_cancelled"): ("Wave",),
    ("uk", "configure.proximity.setup.local"): ("Touch-to-wake",),
    ("uk", "configure.proximity.setup.no_source"): ("Wake-to-wave", "Touch-to-wake"),
    ("uk", "configure.zigbee.join_confirm"): ("Repeater",),
    ("uk", "configure.zigbee.join_help"): ("permit-join", "Repeater"),
    ("uk", "dashboard.banner.companion_url.explanation"): ("URL",),
    ("uk", "dashboard.banner.companion_url.repair"): ("URL",),
    ("uk", "dashboard.banner.companion_url.title"): ("Companion", "URL"),
    ("uk", "dashboard.banner.proximity_learning.title"): ("Wake on wave",),
    ("uk", "dashboard.banner.proximity_learning.touch_available"): ("Touch-to-wake",),
    ("uk", "dashboard.banner.zoom.explanation"): ("Companion",),
    ("uk", "dashboard.capability.note.daemon_sandbox_path"): ("root",),
    ("uk", "dashboard.capability.note.led_unreachable"): ("root",),
    ("uk", "dashboard.capability.note.preferred_route_prefix"): ("root",),
    ("uk", "dashboard.capability.note.rockchip_led_direct"): ("Rockchip", "app-direct"),
    ("uk", "dashboard.capability.note.rockchip_led_helper"): ("Rockchip", "ioctl", "root"),
    ("uk", "dashboard.capability.note.root_or_helper"): ("root",),
    ("uk", "dashboard.capability.root_su"): ("root",),
    ("uk", "dashboard.inspect.enable_in_companion"): ("Companion",),
    ("uk", "dashboard.inspect.instructions"): ("Companion",),
    # Chrome DevTools exposes these controls in English on chrome://inspect.
    ("uk", "dashboard.inspect.running"): ("Remote Target", "inspect"),
    ("uk", "dashboard.responsiveness.heap_churn"): ("heap",),
    ("uk", "dashboard.responsiveness.tap_breakdown"): ("ms",),
    ("uk", "dashboard.state_stream.main_thread_detail"): ("ms",),
    ("uk", "entities.issue.button-card-limited-support.reason"): ("config-template",),
    # Auto-entities is the card name, not a generic phrase for entities.
    ("uk", "entities.issue.auto-entities-options-dynamic.summary"): ("Auto-entities",),
    ("uk", "entities.issue.auto-entities-options-javascript.summary"): ("Auto-entities",),
    ("uk", "entities.issue.auto-entities-seed-row-dynamic.summary"): ("Auto-entities",),
    ("uk", "entities.issue.auto-entities-typed-row-dynamic.summary"): ("Auto-entities",),
    ("uk", "install.apk_status.disabled"): ("install",),
    ("uk", "install.apk_status.no_root"): ("root", "helper"),
    ("uk", "install.backup.companion.helper_required"): ("helper", "Companion",),
    ("uk", "install.backup.description.config_only"): ("config",),
    ("uk", "install.backup.description.with_companion"): ("config", "Companion",),
    ("uk", "install.backup.dynamic.restore_confirm"): ("Companion",),
    ("uk", "install.components.play_managed"): ("Play",),
    ("uk", "install.presentation.companion_prior_files_retained"): ("Companion",),
    ("uk", "install.presentation.companion_relaunch_unconfirmed"): ("Companion",),
    ("uk", "install.presentation.guard_db_arm_not_started"): ("Guard DB", "ARM"),
    ("uk", "install.presentation.guard_db_candidate_discard_finished"): ("Guard",),
    ("uk", "install.presentation.guard_db_candidate_staging_finished"): ("Guard",),
    ("uk", "install.presentation.guard_db_retirement_settled"): ("Guard DB",),
    ("uk", "install.presentation.install_guard_db_owned"): ("Guard DB",),
    ("uk", "install.presentation.restore_app_state_invalid"): ("app_state",),
    ("uk", "install.presentation.restore_companion_section_invalid"): ("Companion",),
    ("uk", "install.presentation.restore_entity_object_invalid"): ("entity_state",),
    ("uk", "install.presentation.status_external_renderer_crash_loop"): ("Companion",),
    ("uk", "install.presentation.status_no_renderer"): ("ℹ",),
    ("uk", "install.presentation.status_storage_critical"): ("WAL",),
    ("uk", "install.presentation.status_storage_warning"): ("WAL",),
    ("uk", "install.progress.companion_repair_failed"): ("root",),
    ("uk", "install.progress.companion_repair_started"): ("Companion",),
    ("uk", "install.progress.companion_repairing"): ("Companion",),
    ("uk", "install.progress.start_failed"): ("root", "daemon"),
    ("uk", "install.status.companion_url_missing.one"): ("Companion", "Host"),
    ("uk", "install.status.companion_url_missing.other"): ("Companion", "Host"),
    ("uk", "profiles.issue.expected-boolean"): ("boolean",),
    ("uk", "runtime.mdns.not_running"): ("mDNS",),
    ("uk", "runtime.mdns.recovering"): ("mDNS",),
    ("uk", "runtime.mdns.stale_address"): ("mDNS",),
    ("uk", "runtime.mdns.unresponsive.one"): ("mDNS",),
    ("uk", "runtime.mdns.unresponsive.other"): ("mDNS",),
    ("uk", "runtime.power_safety.action.acknowledgeable"): ("stay-awake",),
    ("uk", "runtime.power_safety.action.repair_degraded"): ("root",),
    ("uk", "runtime.power_safety.action.repair_limited"): ("stay-awake",),
    ("uk", "runtime.power_safety.action.review"): ("stay-awake",),
    ("uk", "settings.ha_client_id.help"): ("config",),
    ("uk", "settings.ha_refresh_token.help"): ("config",),
    ("uk", "settings.ha_token_expiry.help"): ("access-token", "access", "refresh"),
    ("uk", "settings.ha_token_expiry.label"): ("access-token",),
    ("uk", "settings.home_dashboard.help"): ("Custom",),
    ("uk", "settings.launcher_package.help"): ("Blank", "Panel launcher"),
    ("uk", "settings.room_temp_offset.help"): ("°C",),
    ("zh-Hans", "install.presentation.status_no_renderer"): ("ℹ",),
    ("zh-Hans", "install.apk.dynamic.paste_url"): ("https://",),
    ("zh-Hans", "install.apk_status.invalid_url"): ("https://",),
    ("zh-Hans", "install.presentation.status_zigbee_legacy_watchdog"): ("LD_LIBRARY_PATH",),
    ("zh-Hans", "entities.dynamic.body"): ("ID",),
    ("zh-Hans", "entities.issue.auto-entities-options-dynamic.summary"): ("Auto-entities",),
    ("zh-Hans", "entities.issue.auto-entities-options-javascript.summary"): ("Auto-entities",),
    ("zh-Hans", "entities.issue.auto-entities-seed-row-dynamic.summary"): ("Auto-entities",),
    ("zh-Hans", "entities.issue.auto-entities-typed-row-dynamic.summary"): ("Auto-entities",),
    ("zh-Hans", "entities.issue.kio\u0073k-mode-dynamic-javascript.recommendation"): ("Kiosk",),
    ("zh-Hans", "entities.status.unresolved_help"): ("ID",),
    ("zh-Hans", "settings.camera_exposure.help"): ("EV",),
    ("zh-Hans", "settings.camera_exposure.summary"): ("EV",),
    ("zh-Hans", "settings.cpu_governor.summary"): ("CPU",),
    ("zh-Hans", "settings.dashboard_fullscreen.summary"): ("Android",),
    ("zh-Hans", "settings.diag_cpu.summary"): ("CPU",),
    ("zh-Hans", "settings.humidity.summary"): ("Android",),
    ("zh-Hans", "settings.kiosk_lock.summary"): ("root",),
    ("zh-Hans", "settings.panel_id.summary"): ("ID",),
    ("zh-Hans", "settings.temperature.summary"): ("Android",),
    ("zh-Hans", "settings.voice_audio_source.summary"): ("Android",),
    ("zh-Hans", "settings.camera_fps.summary"): ("URL",),
    ("zh-Hans", "settings.camera_kbps.summary"): ("URL",),
    ("zh-Hans", "settings.camera_resolution.summary"): ("URL",),
    ("zh-Hans", "settings.kiosk_lock.help"): ("root",),
    ("zh-Hans", "settings.voice_enabled.help"): ("Assist",),
    ("zh-Hans", "settings.voice_pipelines.help"): ("Assist", "ID"),
}
CONTEXT_ROOT_KEYS = {
    "schema", "id", "productContext", "instruction", "license", "notice", "sources", "terms",
}
CONTEXT_SOURCE_KEYS = {"id", "repository", "revision", "artifact", "artifactSha256", "license"}
CONTEXT_TERM_KEYS = {"id", "meaning", "english", "source", "sourceKey", "translations"}


class CatalogueError(ValueError):
    pass


def _unique_object(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise CatalogueError(f"duplicate JSON key: {key}")
        result[key] = value
    return result


def read_json(path: Path) -> dict[str, Any]:
    try:
        value = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=_unique_object)
    except (OSError, UnicodeError, json.JSONDecodeError) as error:
        raise CatalogueError(f"{path}: {error}") from error
    if not isinstance(value, dict):
        raise CatalogueError(f"{path}: root must be an object")
    return value


def exact_keys(value: dict[str, Any], expected: set[str], owner: str) -> None:
    if set(value) != expected:
        raise CatalogueError(f"{owner}: expected keys {sorted(expected)}, got {sorted(value)}")


def source_hash(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def contains_literal(text: str, literal: str) -> bool:
    return re.search(
        rf"(?<![A-Za-z0-9_]){re.escape(literal)}(?![A-Za-z0-9_])",
        text,
    ) is not None


def unprotected_text(text: str, source_record: dict[str, Any]) -> str:
    result = text
    protected = list(source_record["placeholders"]) + list(source_record["frozen"])
    for token in sorted(protected, key=len, reverse=True):
        result = result.replace(token, " ")
    return result


def remove_literal(text: str, literal: str) -> str:
    return re.sub(
        rf"(?<![A-Za-z0-9_]){re.escape(literal)}(?![A-Za-z0-9_])",
        " ",
        text,
    )


def validate_target_script_policies() -> None:
    """Require an explicit, supported script policy for every target locale."""
    if set(TARGET_SCRIPT_POLICIES) != LOCALES:
        raise CatalogueError("target script policies must exactly cover supported locales")
    invalid = sorted(
        locale for locale, policy in TARGET_SCRIPT_POLICIES.items()
        if policy not in {"latin", "han", "ukrainian-cyrillic"}
    )
    if invalid:
        raise CatalogueError(f"target script policy is invalid for: {', '.join(invalid)}")
    incorrect_required = sorted(
        locale for locale, required_policy in REQUIRED_TARGET_SCRIPT_POLICIES.items()
        if locale in LOCALES and TARGET_SCRIPT_POLICIES.get(locale) != required_policy
    )
    if incorrect_required:
        raise CatalogueError(
            f"target script policy violates locale requirement for: {', '.join(incorrect_required)}"
        )


def validate_target_language(key: str, text: str, locale: str, source_record: dict[str, Any]) -> None:
    validate_target_script_policies()
    policy = TARGET_SCRIPT_POLICIES.get(locale)
    if policy is None:
        raise CatalogueError(f"{locale}: target locale is unsupported")
    source_visible = unprotected_text(source_record["text"], source_record)
    target_visible = unprotected_text(text, source_record)
    if not LATIN_RE.search(source_visible):
        if policy != "ukrainian-cyrillic" or not any(
            character.isalpha() for character in target_visible
        ):
            return
    for literal in TARGET_LITERAL_EXCEPTIONS.get((locale, key), ()):
        target_visible = remove_literal(target_visible, literal)
    if policy == "han":
        if not HAN_RE.search(target_visible):
            raise CatalogueError(f"{key}: {locale} target has no Han text")
        residual = sorted({word.casefold() for word in ENGLISH_WORD_RE.findall(target_visible)})
        if residual:
            raise CatalogueError(f"{key}: residual English words: {', '.join(residual)}")
        if any(character.isalpha() and not HAN_RE.fullmatch(character) for character in target_visible):
            raise CatalogueError(f"{key}: {locale} target has unexpected script")
    elif policy == "latin":
        # A reviewed, exact label may consist entirely of protected technical tokens.
        if (
            not LATIN_RE.search(target_visible)
            and UNCHANGED_TARGET_EXCEPTIONS.get((locale, key)) != text
        ) or any(
            character.isalpha() and not LATIN_RE.fullmatch(character)
            for character in target_visible
        ):
            raise CatalogueError(f"{key}: {locale} target has unexpected script")
        if (
            target_visible.strip().casefold() == source_visible.strip().casefold()
            and UNCHANGED_TARGET_EXCEPTIONS.get((locale, key)) != text
        ):
            raise CatalogueError(f"{key}: target is unchanged English")
    elif policy == "ukrainian-cyrillic":
        if not UKRAINIAN_CYRILLIC_RE.search(target_visible):
            raise CatalogueError(f"{key}: {locale} target has no Ukrainian Cyrillic text")
        if RUSSIA_OR_RUSSIAN_CYRILLIC_RE.search(target_visible):
            raise CatalogueError(f"{key}: {locale} target contains prohibited Cyrillic locale term")
        unexpected = sorted({
            character
            for character in target_visible
            if character.isalpha() and character not in UKRAINIAN_ALPHABETIC_CHARACTERS
        })
        if unexpected:
            codepoints = ", ".join(f"U+{ord(character):04X}" for character in unexpected)
            raise CatalogueError(f"{key}: {locale} target has unexpected script: {codepoints}")


# Settings help carries a small markdown subset (paragraphs, "- " lists, **bold**, *italic*, `code`,
# [text](url)) that Configure renders into text nodes. A translation keeps every marker, the code
# spans and link targets verbatim, and the paragraph and list structure; only words change.
MARKUP_KEY_RE = re.compile(r"settings\.[a-z0-9_]+\.(?:help|promoted_help)\Z")
CODE_SPAN_RE = re.compile(r"`([^`]+)`")
LINK_TARGET_RE = re.compile(r"\[[^\]]+\]\(([^)]+)\)")


def markup_signature(text: str) -> tuple[Any, ...]:
    without_code = CODE_SPAN_RE.sub("", text)
    return (
        without_code.count("**"),
        without_code.replace("**", "").count("*"),
        sorted(CODE_SPAN_RE.findall(text)),
        sorted(LINK_TARGET_RE.findall(without_code)),
        sum(1 for line in text.split("\n") if re.match(r"\s*- ", line)),
        len(re.findall(r"\n\s*\n", text)),
    )


def changed_markup(key: str, translation: str, source_text: str) -> bool:
    return bool(MARKUP_KEY_RE.fullmatch(key)) and markup_signature(translation) != markup_signature(source_text)


def validate_target_text_hygiene(key: str, text: str, source_text: str | None = None) -> None:
    newline_runs = tuple(len(run) for run in re.findall(r"\n+", text))
    # Settings help keeps its markdown paragraphs and list lines: a translation may break lines
    # exactly where the English does, never elsewhere.
    allows_markup_breaks = (
        source_text is not None
        and bool(MARKUP_KEY_RE.fullmatch(key))
        and newline_runs == tuple(len(run) for run in re.findall(r"\n+", source_text))
        and all(re.split(r"\n+", text))
    )
    paragraphs = text.split("\n\n")
    allows_paragraph_breaks = (
        len(paragraphs) == TARGET_PARAGRAPH_COUNTS.get(key)
        and all(paragraph and "\n" not in paragraph for paragraph in paragraphs)
    )
    expected_runs = TARGET_NEWLINE_RUNS.get(key)
    newline_parts = re.split(r"\n+", text)
    allows_structured_breaks = (
        expected_runs is not None
        and tuple(len(run) for run in re.findall(r"\n+", text)) == expected_runs
        and all(newline_parts)
    )
    unsafe = sorted({
        f"U+{ord(character):04X}"
        for character in text
        if unicodedata.category(character) in {"Cc", "Cf"}
        and not (character == "\n" and (allows_paragraph_breaks or allows_structured_breaks or allows_markup_breaks))
    })
    if unsafe:
        raise CatalogueError(f"{key}: target contains unsafe control or format characters: {', '.join(unsafe)}")


def string_list(value: Any, owner: str, *, distinct: bool = True) -> list[str]:
    if not isinstance(value, list) or not all(isinstance(item, str) for item in value):
        raise CatalogueError(f"{owner}: expected an array of strings")
    if any(not item for item in value):
        raise CatalogueError(f"{owner}: empty value")
    if distinct and len(value) != len(set(value)):
        raise CatalogueError(f"{owner}: duplicate value")
    return value


def validate_source(path: Path) -> dict[str, Any]:
    root = read_json(path)
    exact_keys(root, SOURCE_ROOT_KEYS, "source root")
    if root["schema"] != SCHEMA or root["locale"] != "en":
        raise CatalogueError("source root: unsupported schema or locale")
    if not isinstance(root["sourceRevision"], str) or not REV_RE.fullmatch(root["sourceRevision"]):
        raise CatalogueError("source root: sourceRevision must be a 40-character lowercase Git SHA")
    strings = root["strings"]
    if not isinstance(strings, dict) or not strings:
        raise CatalogueError("source root: strings must be a non-empty object")
    if list(strings) != sorted(strings):
        raise CatalogueError("source root: strings must use canonical key order")
    for key, record in strings.items():
        if not KEY_RE.fullmatch(key) or not isinstance(record, dict):
            raise CatalogueError(f"invalid source record: {key}")
        exact_keys(record, SOURCE_RECORD_KEYS, key)
        text = record["text"]
        if not isinstance(text, str) or not text:
            raise CatalogueError(f"{key}: text must be non-empty")
        if record["sourceHash"] != source_hash(text):
            raise CatalogueError(f"{key}: sourceHash mismatch")
        if record["surface"] not in SOURCE_SURFACES or not isinstance(record["context"], str) or not record["context"].strip():
            raise CatalogueError(f"{key}: invalid surface or context")
        if record["risk"] not in {"ordinary", "setup", "consequential"}:
            raise CatalogueError(f"{key}: invalid risk")
        siblings = string_list(record["siblings"], f"{key}.siblings")
        if any(sibling not in strings for sibling in siblings):
            raise CatalogueError(f"{key}: unknown sibling")
        placeholders = string_list(record["placeholders"], f"{key}.placeholders", distinct=False)
        if placeholders != PLACEHOLDER_RE.findall(text):
            raise CatalogueError(f"{key}: placeholder metadata mismatch")
        frozen = string_list(record["frozen"], f"{key}.frozen")
        if any(token not in text for token in frozen):
            raise CatalogueError(f"{key}: frozen literal missing from English text")
        missing_required = [
            literal for literal in REQUIRED_FROZEN_LITERALS
            if contains_literal(text, literal) and literal not in frozen
        ]
        if missing_required:
            raise CatalogueError(
                f"{key}: required frozen literal missing: {', '.join(missing_required)}"
            )
        soft, hard = record["softMaxChars"], record["hardMaxChars"]
        if not isinstance(soft, int) or not isinstance(hard, int) or soft <= 0 or hard < soft or hard < len(text):
            raise CatalogueError(f"{key}: invalid layout budget")
    return root


def validate_target(
    path: Path,
    source: dict[str, Any],
    *,
    expected_locale: str | None = None,
) -> dict[str, Any]:
    validate_target_script_policies()
    root = read_json(path)
    exact_keys(root, TARGET_ROOT_KEYS, "target root")
    if root["schema"] != SCHEMA or root["locale"] not in LOCALES:
        raise CatalogueError("target root: unsupported schema or locale")
    if expected_locale is not None and root["locale"] != expected_locale:
        raise CatalogueError(f"target root: locale {root['locale']} does not match {expected_locale}")
    if not isinstance(root["sourceRevision"], str) or not REV_RE.fullmatch(root["sourceRevision"]):
        raise CatalogueError("target root: sourceRevision must be a 40-character lowercase Git SHA")
    records = root["strings"]
    if not isinstance(records, dict):
        raise CatalogueError("target root: strings must be an object")
    for key, record in records.items():
        if not KEY_RE.fullmatch(key) or not isinstance(record, dict):
            raise CatalogueError(f"target contains invalid record: {key}")
        exact_keys(record, TARGET_RECORD_KEYS, key)
        text = record["text"]
        if not isinstance(text, str) or not text:
            raise CatalogueError(f"{key}: target text must be non-empty")
        validate_target_text_hygiene(key, text, source["strings"].get(key, {}).get("text"))
        if len(text) > MAX_TARGET_TEXT_CHARS:
            raise CatalogueError(f"{key}: target text is unreasonably large")
        if not isinstance(record["sourceHash"], str) or not SHA_RE.fullmatch(record["sourceHash"]):
            raise CatalogueError(f"{key}: invalid source hash")
        if record["state"] not in STATES:
            raise CatalogueError(f"{key}: invalid state")
        source_record = source["strings"].get(key)
        if source_record is None or record["sourceHash"] != source_record["sourceHash"]:
            continue
        if record["state"] == "english-fallback" and text != source_record["text"]:
            raise CatalogueError(f"{key}: English fallback does not equal its source")
        if Counter(PLACEHOLDER_RE.findall(text)) != Counter(source_record["placeholders"]):
            raise CatalogueError(f"{key}: changed placeholders")
        if any(text.count(token) != source_record["text"].count(token) for token in source_record["frozen"]):
            raise CatalogueError(f"{key}: changed frozen literal")
        if changed_markup(key, text, source_record["text"]):
            raise CatalogueError(f"{key}: changed markup")
        if len(text) > source_record["hardMaxChars"]:
            raise CatalogueError(f"{key}: hard length budget exceeded")
        if record["state"] != "english-fallback":
            validate_target_language(key, text, root["locale"], source_record)
    return root


def git_head(worktree: Path) -> str:
    head = subprocess.run(
        ["git", "rev-parse", "HEAD"], cwd=worktree, text=True, check=True,
        stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    ).stdout.strip()
    if not REV_RE.fullmatch(head):
        raise CatalogueError("could not resolve an exact Git HEAD")
    return head


def require_clean(worktree: Path) -> None:
    status = subprocess.run(
        ["git", "status", "--porcelain"], cwd=worktree, text=True, check=True,
        stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    ).stdout
    if status:
        raise CatalogueError("translation input must be exported from a clean committed worktree")


def require_committed_catalogue(worktree: Path, path: Path, relative_path: Path, owner: str) -> None:
    canonical = worktree.resolve() / relative_path
    if path.resolve() != canonical:
        raise CatalogueError(f"{owner} must be the canonical catalogue inside the selected worktree")
    committed = subprocess.run(
        ["git", "show", f"HEAD:{relative_path.as_posix()}"],
        cwd=worktree,
        check=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    ).stdout
    try:
        current = path.read_bytes()
    except OSError as error:
        raise CatalogueError(f"{owner}: {error}") from error
    if current != committed:
        raise CatalogueError(f"{owner} bytes do not match the selected Git HEAD")


def write_json_atomic(path: Path, value: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    rendered = json.dumps(value, ensure_ascii=False, indent=2, sort_keys=True) + "\n"
    with tempfile.NamedTemporaryFile("w", encoding="utf-8", dir=path.parent, delete=False) as handle:
        temporary = Path(handle.name)
        handle.write(rendered)
        handle.flush()
        os.fsync(handle.fileno())
    os.replace(temporary, path)


def export_batch(source_path: Path, locale: str, output: Path, worktree: Path) -> None:
    if locale not in LOCALES:
        raise CatalogueError(f"unsupported target locale: {locale}")
    require_clean(worktree)
    canonical_source = worktree.resolve() / "app/src/main/assets/i18n/en.json"
    if source_path.resolve() != canonical_source:
        raise CatalogueError("source must be the canonical catalogue inside the selected worktree")
    source = validate_source(source_path)
    source_bytes = source_path.read_bytes()
    committed_source = subprocess.run(
        ["git", "show", "HEAD:app/src/main/assets/i18n/en.json"], cwd=worktree, check=True,
        stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    ).stdout
    if source_bytes != committed_source:
        raise CatalogueError("source catalogue bytes do not match the selected Git HEAD")
    messages = source["strings"]
    records: list[dict[str, Any]] = []
    for key in sorted(messages):
        record = messages[key]
        siblings = [
            {"key": sibling, "english": messages[sibling]["text"]}
            for sibling in record["siblings"]
        ]
        records.append({
            "key": key,
            "english": record["text"],
            "sourceHash": record["sourceHash"],
            "surface": record["surface"],
            "context": record["context"],
            "risk": record["risk"],
            "siblings": siblings,
            "placeholders": record["placeholders"],
            "frozen": record["frozen"],
            "softMaxChars": record["softMaxChars"],
            "hardMaxChars": record["hardMaxChars"],
        })
    batch = {
        "schema": SCHEMA,
        "publicRevision": git_head(worktree),
        "sourceRevision": source["sourceRevision"],
        "sourceCatalogueHash": hashlib.sha256(source_bytes).hexdigest(),
        "sourceLocale": "en",
        "targetLocale": locale,
        "records": records,
    }
    write_json_atomic(output, batch)


def candidate_to_target(source_path: Path, candidate_path: Path, output: Path) -> None:
    source = validate_source(source_path)
    candidate = read_json(candidate_path)
    exact_keys(candidate, CANDIDATE_ROOT_KEYS, "candidate root")
    locale = candidate["targetLocale"]
    if candidate["schema"] != SCHEMA or locale not in LOCALES:
        raise CatalogueError("candidate root: unsupported schema or target locale")
    if candidate["sourceRevision"] != source["sourceRevision"]:
        raise CatalogueError("candidate root: stale sourceRevision")
    catalogue_hash = hashlib.sha256(source_path.read_bytes()).hexdigest()
    if candidate["sourceCatalogueHash"] != catalogue_hash:
        raise CatalogueError("candidate root: stale sourceCatalogueHash")
    translations = candidate["translations"]
    if not isinstance(translations, list):
        raise CatalogueError("candidate translations must be an array")
    wanted = sorted(source["strings"])
    if len(translations) != len(wanted):
        raise CatalogueError("candidate does not have exact source coverage")
    target_strings: dict[str, Any] = {}
    for index, (expected_key, item) in enumerate(zip(wanted, translations)):
        if not isinstance(item, dict):
            raise CatalogueError(f"candidate record {index} must be an object")
        exact_keys(item, CANDIDATE_RECORD_KEYS, f"candidate record {index}")
        if item["key"] != expected_key:
            raise CatalogueError(f"candidate record {index}: expected {expected_key}, got {item['key']}")
        translation = item["translation"]
        if not isinstance(translation, str) or not translation:
            raise CatalogueError(f"{expected_key}: empty translation")
        source_record = source["strings"][expected_key]
        if Counter(PLACEHOLDER_RE.findall(translation)) != Counter(source_record["placeholders"]):
            raise CatalogueError(f"{expected_key}: changed placeholders")
        if any(translation.count(token) != source_record["text"].count(token) for token in source_record["frozen"]):
            raise CatalogueError(f"{expected_key}: changed frozen literal")
        if changed_markup(expected_key, translation, source_record["text"]):
            raise CatalogueError(f"{expected_key}: changed markup")
        if len(translation) > source_record["hardMaxChars"]:
            raise CatalogueError(f"{expected_key}: hard length budget exceeded")
        validate_target_language(expected_key, translation, locale, source_record)
        target_strings[expected_key] = {
            "text": translation,
            "sourceHash": source_record["sourceHash"],
            "state": "machine-draft",
        }
    target = {
        "schema": SCHEMA,
        "locale": locale,
        "sourceRevision": source["sourceRevision"],
        "strings": target_strings,
    }
    validate_target_value = output.parent / f".{output.name}.validation"
    write_json_atomic(validate_target_value, target)
    try:
        validate_target(validate_target_value, source)
        os.replace(validate_target_value, output)
    finally:
        validate_target_value.unlink(missing_ok=True)


def merge_candidate(
    source_path: Path,
    base_target_path: Path,
    candidate_path: Path,
    output: Path,
) -> None:
    source = validate_source(source_path)
    base = validate_target(base_target_path, source, expected_locale=base_target_path.stem)
    candidate = read_json(candidate_path)
    exact_keys(candidate, CANDIDATE_ROOT_KEYS, "candidate root")
    locale = candidate["targetLocale"]
    if candidate["schema"] != SCHEMA or locale not in LOCALES or locale != base["locale"]:
        raise CatalogueError("candidate root: unsupported or mismatched target locale")
    if candidate["sourceRevision"] != source["sourceRevision"]:
        raise CatalogueError("candidate root: stale sourceRevision")
    catalogue_hash = hashlib.sha256(source_path.read_bytes()).hexdigest()
    if candidate["sourceCatalogueHash"] != catalogue_hash:
        raise CatalogueError("candidate root: stale sourceCatalogueHash")
    translations = candidate["translations"]
    if not isinstance(translations, list) or not translations:
        raise CatalogueError("partial candidate translations must be a non-empty array")
    selected: dict[str, str] = {}
    previous_key: str | None = None
    for index, item in enumerate(translations):
        if not isinstance(item, dict):
            raise CatalogueError(f"candidate record {index} must be an object")
        exact_keys(item, CANDIDATE_RECORD_KEYS, f"candidate record {index}")
        key, translation = item["key"], item["translation"]
        if key not in source["strings"]:
            raise CatalogueError(f"candidate record {index}: unknown key {key}")
        if previous_key is not None and key <= previous_key:
            raise CatalogueError("partial candidate keys must be unique and in canonical order")
        previous_key = key
        if not isinstance(translation, str) or not translation:
            raise CatalogueError(f"{key}: empty translation")
        old = base["strings"].get(key)
        source_record = source["strings"][key]
        if old and old["state"] == "community-corrected" and old["sourceHash"] == source_record["sourceHash"]:
            raise CatalogueError(f"{key}: current community correction is protected")
        if Counter(PLACEHOLDER_RE.findall(translation)) != Counter(source_record["placeholders"]):
            raise CatalogueError(f"{key}: changed placeholders")
        if any(translation.count(token) != source_record["text"].count(token) for token in source_record["frozen"]):
            raise CatalogueError(f"{key}: changed frozen literal")
        if changed_markup(key, translation, source_record["text"]):
            raise CatalogueError(f"{key}: changed markup")
        if len(translation) > source_record["hardMaxChars"]:
            raise CatalogueError(f"{key}: hard length budget exceeded")
        validate_target_language(key, translation, locale, source_record)
        selected[key] = translation

    # Removed source keys are never renderable. Drop them from the public merged artifact; any
    # review value worth retaining belongs in the candidate plan/evidence, not an accumulating
    # runtime catalogue orphan.
    merged_strings = {
        key: value for key, value in base["strings"].items()
        if key in source["strings"]
    }
    for key, translation in selected.items():
        source_record = source["strings"][key]
        merged_strings[key] = {
            "text": translation,
            "sourceHash": source_record["sourceHash"],
            "state": "machine-draft",
        }
    merged = {
        "schema": SCHEMA,
        "locale": locale,
        "sourceRevision": source["sourceRevision"],
        "strings": merged_strings,
    }
    validation_path = output.parent / f".{output.name}.validation"
    write_json_atomic(validation_path, merged)
    try:
        validate_target(validation_path, source, expected_locale=locale)
        os.replace(validation_path, output)
    finally:
        validation_path.unlink(missing_ok=True)


def paths_alias(first: Path, second: Path) -> bool:
    if first.resolve() == second.resolve() or entry_identity(first) == entry_identity(second):
        return True
    try:
        return first.exists() and second.exists() and os.path.samefile(first, second)
    except OSError:
        return False


def read_community_replacement(path: Path, key: str) -> str:
    try:
        with path.open("rb") as handle:
            data = handle.read(MAX_REPLACEMENT_FILE_BYTES + 1)
    except OSError as error:
        raise CatalogueError(f"{path}: {error}") from error
    if len(data) > MAX_REPLACEMENT_FILE_BYTES:
        raise CatalogueError(f"{key}: community correction is unreasonably large")
    try:
        replacement = data.decode("utf-8")
    except UnicodeError as error:
        raise CatalogueError(f"{path}: {error}") from error
    if replacement.endswith("\r\n"):
        replacement = replacement[:-2]
    elif replacement.endswith("\n"):
        replacement = replacement[:-1]
    if not replacement:
        raise CatalogueError(f"{key}: empty community correction")
    if len(replacement) > MAX_TARGET_TEXT_CHARS:
        raise CatalogueError(f"{key}: community correction is unreasonably large")
    return replacement


def apply_community_correction(
    worktree: Path,
    source_path: Path,
    base_target_path: Path,
    locale: str,
    key: str,
    expected_source_hash: str,
    expected_target_hash: str,
    replacement_path: Path,
    output: Path,
) -> None:
    if locale not in LOCALES:
        raise CatalogueError(f"unsupported target locale: {locale}")
    if not SHA_RE.fullmatch(expected_source_hash):
        raise CatalogueError("expected source hash must be a lowercase SHA-256")
    if not SHA_RE.fullmatch(expected_target_hash):
        raise CatalogueError("expected target hash must be a lowercase SHA-256")
    require_clean(worktree)
    worktree_root = worktree.resolve()
    resolved_output = output.resolve()
    if resolved_output == worktree_root or worktree_root in resolved_output.parents:
        raise CatalogueError("correction output must be outside the selected worktree")
    catalogue_dir = Path("app/src/main/assets/i18n")
    require_committed_catalogue(worktree, source_path, catalogue_dir / "en.json", "source")
    require_committed_catalogue(
        worktree,
        base_target_path,
        catalogue_dir / f"{locale}.json",
        "target",
    )
    for input_path, owner in (
        (source_path, "source catalogue"),
        (base_target_path, "target catalogue"),
        (replacement_path, "replacement file"),
    ):
        if paths_alias(output, input_path):
            raise CatalogueError(f"correction output must not overwrite the {owner}")
    if output.exists() or output.is_symlink():
        raise CatalogueError("correction output already exists")

    source = validate_source(source_path)
    base = validate_target(base_target_path, source, expected_locale=locale)
    source_record = source["strings"].get(key)
    if source_record is None:
        raise CatalogueError(f"unknown source key: {key}")
    current = base["strings"].get(key)
    if current is None:
        raise CatalogueError(f"target has no current record for key: {key}")
    if source_record["sourceHash"] != expected_source_hash:
        raise CatalogueError(f"{key}: expected English source hash is stale")
    if current["sourceHash"] != source_record["sourceHash"]:
        raise CatalogueError(f"{key}: target record is stale against the English source")
    if source_hash(current["text"]) != expected_target_hash:
        raise CatalogueError(f"{key}: expected current target hash is stale")
    if current["state"] == "community-corrected":
        raise CatalogueError(f"{key}: current community correction is protected")
    replacement = read_community_replacement(replacement_path, key)

    corrected = {
        "schema": SCHEMA,
        "locale": locale,
        "sourceRevision": source["sourceRevision"],
        "strings": dict(base["strings"]),
    }
    corrected["strings"][key] = {
        "text": replacement,
        "sourceHash": source_record["sourceHash"],
        "state": "community-corrected",
    }
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(
        "w",
        encoding="utf-8",
        dir=output.parent,
        prefix=f".{output.name}.validation.",
        delete=False,
    ) as handle:
        validation_path = Path(handle.name)
        handle.write(json.dumps(corrected, ensure_ascii=False, indent=2, sort_keys=True) + "\n")
        handle.flush()
        os.fsync(handle.fileno())
    try:
        validate_target(validation_path, source, expected_locale=locale)
        try:
            os.link(validation_path, output)
        except FileExistsError as error:
            raise CatalogueError("correction output already exists") from error
        except OSError as error:
            raise CatalogueError(f"could not create correction output: {error}") from error
    finally:
        validation_path.unlink(missing_ok=True)


def file_hash(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def coverage(
    count: int,
    total: int,
    *,
    keys: set[str] | None = None,
) -> dict[str, Any]:
    result: dict[str, Any] = {
        "count": count,
        "percent": round(count * 100 / total, 2),
    }
    if keys is not None:
        result["keys"] = sorted(keys)
    return result


def grouped_counts(
    source_strings: dict[str, Any],
    records: dict[str, Any],
    stale_keys: set[str],
    translated_keys: set[str],
    dimension: str,
) -> dict[str, Any]:
    groups: dict[str, set[str]] = {}
    for key, record in source_strings.items():
        groups.setdefault(record[dimension], set()).add(key)

    result: dict[str, Any] = {}
    record_keys = set(records)
    for name in sorted(groups):
        keys = groups[name]
        present_keys = keys & record_keys
        group_stale = keys & stale_keys
        group_current = present_keys - group_stale
        group_translated = keys & translated_keys
        states = Counter(records[key]["state"] for key in present_keys)
        result[name] = {
            "source": len(keys),
            "stateCounts": {state: states[state] for state in sorted(STATES)},
            "missing": len(keys - record_keys),
            "stale": len(group_stale),
            "current": len(group_current),
            "translated": len(group_translated),
            "fallback": len(keys - group_translated),
        }
    return result


def report_context_path(source_path: Path, context_path: Path | None) -> Path | None:
    if context_path is not None:
        return context_path
    candidate = source_path.parent / "context" / "home-assistant-terminology.json"
    return candidate if candidate.is_file() else None


def context_report(path: Path) -> dict[str, Any]:
    root = read_json(path)
    exact_keys(root, CONTEXT_ROOT_KEYS, "terminology context root")
    if (
        root["schema"] != SCHEMA
        or not isinstance(root["id"], str)
        or not re.fullmatch(r"[a-z0-9]+(?:-[a-z0-9]+)*", root["id"])
        or not isinstance(root["productContext"], str)
        or not root["productContext"].strip()
        or not isinstance(root["instruction"], str)
        or not root["instruction"].strip()
        or root["license"] != "Apache-2.0"
        or not isinstance(root["notice"], str)
        or not root["notice"].strip()
        or not isinstance(root["sources"], list)
        or not root["sources"]
        or not isinstance(root["terms"], list)
        or not root["terms"]
    ):
        raise CatalogueError("malformed terminology context")

    pins: list[dict[str, str]] = []
    source_ids: list[str] = []
    for source in root["sources"]:
        if not isinstance(source, dict):
            raise CatalogueError("malformed terminology context source")
        exact_keys(source, CONTEXT_SOURCE_KEYS, "terminology context source")
        if (
            not isinstance(source["id"], str)
            or not re.fullmatch(r"[a-z0-9]+(?:-[a-z0-9]+)*", source["id"])
            or not isinstance(source["repository"], str)
            or not source["repository"].startswith("https://github.com/home-assistant/")
            or not isinstance(source["revision"], str)
            or not REV_RE.fullmatch(source["revision"])
            or not isinstance(source["artifact"], str)
            or not source["artifact"].strip()
            or not isinstance(source["artifactSha256"], str)
            or not SHA_RE.fullmatch(source["artifactSha256"])
            or source["license"] != "Apache-2.0"
        ):
            raise CatalogueError("malformed terminology context source pin")
        source_ids.append(source["id"])
        pins.append({
            "id": source["id"],
            "revision": source["revision"],
            "artifactSha256": source["artifactSha256"],
        })
    if source_ids != sorted(source_ids) or len(source_ids) != len(set(source_ids)):
        raise CatalogueError("terminology context sources are not unique canonical ids")

    term_ids: list[str] = []
    known_sources = set(source_ids)
    for term in root["terms"]:
        if not isinstance(term, dict):
            raise CatalogueError("malformed terminology context term")
        exact_keys(term, CONTEXT_TERM_KEYS, "terminology context term")
        translations = term["translations"]
        expected_locales = LOCALES
        # The pinned sources lack suitable Bokmål and Romanian wording for these terms.
        if term["id"] == "connected-to-home-assistant":
            expected_locales = LOCALES - {"nb", "ro"}
        elif term["id"] == "security":
            expected_locales = LOCALES - {"ro"}
        if (
            not isinstance(term["id"], str)
            or not re.fullmatch(r"[a-z0-9]+(?:-[a-z0-9]+)*", term["id"])
            or not isinstance(term["meaning"], str)
            or not term["meaning"].strip()
            or not isinstance(term["english"], str)
            or not term["english"].strip()
            or not isinstance(term["source"], str)
            or term["source"] not in known_sources
            or not isinstance(term["sourceKey"], str)
            or not term["sourceKey"].strip()
            or not isinstance(translations, dict)
            or set(translations) != expected_locales
            or any(not isinstance(text, str) or not text.strip() for text in translations.values())
        ):
            raise CatalogueError("malformed terminology context term value")
        if list(translations) != sorted(translations):
            raise CatalogueError("terminology context translations are not in canonical locale order")
        term_ids.append(term["id"])
    if term_ids != sorted(term_ids) or len(term_ids) != len(set(term_ids)):
        raise CatalogueError("terminology context terms are not unique canonical ids")

    return {
        "id": root["id"],
        "fileSha256": file_hash(path),
        "terms": len(root["terms"]),
        "sourcePins": pins,
    }


def catalogue_report(
    source_path: Path,
    target_paths: list[Path],
    context_path: Path | None = None,
) -> dict[str, Any]:
    """Return deterministic per-locale catalogue and runtime-fallback counts."""
    if not target_paths:
        raise CatalogueError("report requires at least one target catalogue")
    source = validate_source(source_path)
    source_strings = source["strings"]
    source_keys = set(source_strings)
    total = len(source_keys)
    locales: dict[str, Any] = {}

    for path in target_paths:
        target = validate_target(path, source, expected_locale=path.stem)
        locale = target["locale"]
        if locale in locales:
            raise CatalogueError(f"duplicate target locale: {locale}")

        records = target["strings"]
        record_keys = set(records)
        present_keys = source_keys & record_keys
        missing_keys = source_keys - record_keys
        stale_keys = {
            key for key in present_keys
            if records[key]["sourceHash"] != source_strings[key]["sourceHash"]
        }
        current_keys = present_keys - stale_keys
        translated_keys = {
            key for key in current_keys if renders(locale, records[key], source_strings[key])
        }
        fallback_keys = source_keys - translated_keys
        state_counts = Counter(record["state"] for record in records.values())

        locales[locale] = {
            "catalogueRecords": len(records),
            "fileSha256": file_hash(path),
            "sourceRevision": target["sourceRevision"],
            "sourceRevisionMatches": target["sourceRevision"] == source["sourceRevision"],
            "stateCounts": {state: state_counts[state] for state in sorted(STATES)},
            "surfaces": grouped_counts(
                source_strings, records, stale_keys, translated_keys, "surface",
            ),
            "risks": grouped_counts(
                source_strings, records, stale_keys, translated_keys, "risk",
            ),
            "missing": coverage(len(missing_keys), total, keys=missing_keys),
            "stale": coverage(len(stale_keys), total, keys=stale_keys),
            "current": coverage(len(current_keys), total),
            "translated": coverage(len(translated_keys), total),
            "fallback": coverage(len(fallback_keys), total),
            "extra": len(record_keys - source_keys),
        }

    resolved_context = report_context_path(source_path, context_path)
    result = {
        "schema": SCHEMA,
        "source": {
            "locale": source["locale"],
            "revision": source["sourceRevision"],
            "fileSha256": file_hash(source_path),
            "strings": total,
            "surfaceCounts": dict(sorted(Counter(
                record["surface"] for record in source_strings.values()
            ).items())),
            "riskCounts": dict(sorted(Counter(
                record["risk"] for record in source_strings.values()
            ).items())),
        },
        "locales": {locale: locales[locale] for locale in sorted(locales)},
    }
    if resolved_context is not None:
        result["context"] = context_report(resolved_context)
    return result


def selected_targets(
    source_path: Path,
    target_paths: list[Path],
    target_dir: Path | None,
) -> list[Path]:
    selected = list(target_paths)
    if target_dir:
        selected.extend(
            path for path in sorted(target_dir.glob("*.json"))
            if path.resolve() != source_path.resolve()
        )
    return selected


def compact_catalogues(source_path: Path, target_dir: Path, output_dir: Path) -> None:
    """Check every catalogue and write what the app reads: one {key: text} file per language."""
    source = validate_source(source_path)["strings"]
    targets = {path.stem: path for path in selected_targets(source_path, [], target_dir)}
    if set(targets) != LOCALES:
        raise CatalogueError(f"{target_dir}: catalogues do not match the supported locales")
    texts = {"en": {key: record["text"] for key, record in source.items()}}
    for locale, path in targets.items():
        records = validate_target(path, {"strings": source}, expected_locale=locale)["strings"]
        texts[locale] = {
            key: record["text"] for key, record in records.items()
            if renders(locale, record, source.get(key))
        }
    files = {
        f"{locale}.json": json.dumps(strings, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()
        for locale, strings in texts.items()
    }
    output_dir.mkdir(parents=True, exist_ok=True)
    for earlier in output_dir.glob("*.json"):
        earlier.unlink()
    for name, content in files.items():
        (output_dir / name).write_bytes(content)


def entry_identity(path: Path) -> tuple[Path, str]:
    absolute = Path(os.path.abspath(path))
    return absolute.parent.resolve(), absolute.name


def report_targets(
    source_path: Path,
    target_paths: list[Path],
    target_dir: Path | None,
    output: Path | None,
    context_path: Path | None = None,
) -> list[Path]:
    selected = selected_targets(source_path, target_paths, target_dir)
    if context_path is not None:
        context_entry = entry_identity(context_path)
        selected = [
            path for path in selected
            if entry_identity(path) != context_entry
        ]
    if output is None:
        return selected

    output_path = output.resolve()
    if output_path == source_path.resolve():
        raise CatalogueError("report output must not overwrite the source catalogue")
    if context_path is not None and output_path == context_path.resolve():
        raise CatalogueError("report output must not overwrite the context artifact")
    if any(output_path == path.resolve() for path in target_paths):
        raise CatalogueError("report output must not overwrite a target catalogue")
    if (
        target_dir is not None
        and output_path.parent == target_dir.resolve()
        and output_path.stem in LOCALES
    ):
        raise CatalogueError("report output must not overwrite a target catalogue")

    output_entry = entry_identity(output)
    selected = [
        path for path in selected
        if entry_identity(path) != output_entry
    ]
    if any(output_path == path.resolve() for path in selected):
        raise CatalogueError("report output must not overwrite a target catalogue")
    return selected


def parser() -> argparse.ArgumentParser:
    result = argparse.ArgumentParser()
    sub = result.add_subparsers(dest="command", required=True)
    validate = sub.add_parser("validate")
    validate.add_argument("--source", type=Path, required=True)
    validate.add_argument("--target", type=Path, action="append", default=[])
    validate.add_argument("--target-dir", type=Path)
    compact = sub.add_parser("compact", help="check the catalogues and write the files the app packages")
    compact.add_argument("--source", type=Path, required=True)
    compact.add_argument("--target-dir", type=Path, required=True)
    compact.add_argument("--output-dir", type=Path, required=True)
    report = sub.add_parser(
        "report",
        help="report per-locale catalogue state, currency, and runtime fallback coverage as JSON",
    )
    report.add_argument("--source", type=Path, required=True)
    report.add_argument("--target", type=Path, action="append", default=[])
    report.add_argument("--target-dir", type=Path)
    report.add_argument("--context", type=Path)
    report.add_argument("--output", type=Path)
    export = sub.add_parser("export")
    export.add_argument("--source", type=Path, required=True)
    export.add_argument("--locale", required=True)
    export.add_argument("--output", type=Path, required=True)
    export.add_argument("--worktree", type=Path, default=Path.cwd())
    candidate = sub.add_parser("validate-candidate")
    candidate.add_argument("--source", type=Path, required=True)
    candidate.add_argument("--candidate", type=Path, required=True)
    candidate.add_argument("--output", type=Path, required=True)
    merge = sub.add_parser("merge-candidate")
    merge.add_argument("--source", type=Path, required=True)
    merge.add_argument("--base-target", type=Path, required=True)
    merge.add_argument("--candidate", type=Path, required=True)
    merge.add_argument("--output", type=Path, required=True)
    correction = sub.add_parser(
        "apply-community-correction",
        help="apply one reviewed contributor correction to a separate target catalogue output",
    )
    correction.add_argument("--source", type=Path, required=True)
    correction.add_argument("--worktree", type=Path, default=Path.cwd())
    correction.add_argument("--base-target", type=Path, required=True)
    correction.add_argument("--locale", required=True)
    correction.add_argument("--key", required=True)
    correction.add_argument("--expected-source-hash", required=True)
    correction.add_argument("--expected-target-hash", required=True)
    correction.add_argument("--replacement-file", type=Path, required=True)
    correction.add_argument("--output", type=Path, required=True)
    return result


def main() -> int:
    args = parser().parse_args()
    try:
        if args.command == "validate":
            source = validate_source(args.source)
            for target in selected_targets(args.source, args.target, args.target_dir):
                validate_target(target, source, expected_locale=target.stem)
        elif args.command == "compact":
            compact_catalogues(args.source, args.target_dir, args.output_dir)
        elif args.command == "report":
            context_path = report_context_path(args.source, args.context)
            report = catalogue_report(
                args.source,
                report_targets(
                    args.source,
                    args.target,
                    args.target_dir,
                    args.output,
                    context_path,
                ),
                context_path,
            )
            if args.output:
                write_json_atomic(args.output, report)
            else:
                print(json.dumps(report, ensure_ascii=False, indent=2, sort_keys=True))
        elif args.command == "export":
            export_batch(args.source, args.locale, args.output, args.worktree)
        elif args.command == "validate-candidate":
            candidate_to_target(args.source, args.candidate, args.output)
        elif args.command == "merge-candidate":
            merge_candidate(args.source, args.base_target, args.candidate, args.output)
        elif args.command == "apply-community-correction":
            apply_community_correction(
                args.worktree,
                args.source,
                args.base_target,
                args.locale,
                args.key,
                args.expected_source_hash,
                args.expected_target_hash,
                args.replacement_file,
                args.output,
            )
        else:
            raise CatalogueError(f"unsupported command: {args.command}")
    except (CatalogueError, subprocess.CalledProcessError) as error:
        print(f"i18n catalogue error: {error}", file=os.sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
