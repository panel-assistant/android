// Install tab: managed-component version pickers + install/update, WebView heal, health audit, radio.
(function () {
  "use strict";
  var own = Object.prototype.hasOwnProperty;
  var projection = {};
  try {
    var projectionNode = document.getElementById('ha-i18n');
    projection = projectionNode ? JSON.parse(projectionNode.textContent || '{}') : {};
    if (!projection || typeof projection !== 'object' || Array.isArray(projection)) projection = {};
  } catch (_) { projection = {}; }
  var locale = window.HaI18n && typeof window.HaI18n.locale === 'string' ? window.HaI18n.locale : (document.documentElement && document.documentElement.lang || 'en');
  var languages = projection.languages && typeof projection.languages === 'object' && !Array.isArray(projection.languages) ? projection.languages : {};
  var t = window.HaI18n.t;
  function localized(key) { return locale === 'en' || languages[key] === locale; }
  // This is an explicit copy of the frozen Install v3 code-to-key contract. Never derive a key from
  // received input: an unknown code must leave the byte-compatible English field untouched.
  var PRESENTATIONS = Object.freeze({"version-install":"install.presentation.version_install","version-upgrade":"install.presentation.version_upgrade","version-downgrade":"install.presentation.version_downgrade","operation-working":"install.presentation.operation_working","operation-cancelled":"install.presentation.operation_cancelled","apk-pending-lost":"install.apk.dynamic.stale","backup-ready":"install.presentation.backup_ready","backup-ready-state-unavailable":"install.presentation.backup_ready_state_unavailable","This backup is incomplete, because the panel could not read part of its own saved data. Its settings are included. Try the backup again.":"install.presentation.backup_cancelled","backup-companion-too-large":"install.presentation.backup_companion_too_large","backup-staging-retained":"install.presentation.backup_staging_retained","backup-no-space":"install.presentation.backup_no_space","This panel does not have enough free space to build a backup. Free some space on the panel, then try again.":"install.presentation.backup_companion_failed","The Home Assistant Companion login could not be read, so nothing was downloaded. Try again, or untick Include Home Assistant Companion login to back up everything else.":"install.presentation.restore_preview_complete","restore-request-rejected":"install.presentation.restore_request_rejected","restore-completed":"install.presentation.restore_completed","restore-completed-with-state":{"stem":"install.restore.state_values","selector":"count"},"restore-completed-state-unavailable":"install.presentation.restore_completed_state_unavailable","restore-partial":"install.presentation.restore_partial","The backup was not fully restored. The lines below show what happened to each part. Restore the same backup again to try the rest.":"install.presentation.restore_failed","The backup was not restored. The lines below show what happened to each part. Restore the backup again; if it fails again, use Send to the developer on the Dashboard tab.":"install.presentation.package_uninstalled","package-uninstall-failed":"install.presentation.package_uninstall_failed","managed-release-unresolved":"install.presentation.managed_release_unresolved","managed-apk-missing":"install.presentation.managed_apk_missing","managed-up-to-date":"install.presentation.managed_up_to_date","managed-install-committed":"install.presentation.managed_install_committed","managed-update-committed":"install.presentation.managed_update_committed","managed-downgrade-committed":"install.presentation.managed_downgrade_committed","managed-pinned":"install.presentation.managed_pinned","managed-safety-cap-refused":"install.presentation.managed_safety_cap_refused","managed-manual-downgrade-required":"install.presentation.managed_manual_downgrade_required","managed-play-managed":"install.presentation.managed_play_managed","install-no-permitted-route":"install.presentation.install_no_permitted_route","install-awaiting-confirmation":"install.presentation.install_awaiting_confirmation","install-download-too-large":"install.presentation.install_download_too_large","install-insufficient-storage":"install.presentation.install_insufficient_storage","install-staging-failed":"install.presentation.install_staging_failed","install-download-failed":"install.presentation.install_download_failed","The {component} download did not complete. Nothing was changed. Try again in a few minutes; if it still fails, check the panel's internet connection.":"install.presentation.install_deferred_saving_state","Panel Assistant is still saving its own data, so the {component} was not installed. Nothing was changed. Wait a minute, then choose or fetch it again.":"install.presentation.install_guard_db_owned","install-durable-rejection":"install.presentation.install_durable_rejection","{component} was not installed because the file did not pass the panel's safety checks. Nothing was changed. Choose another version, or try again later.":"install.presentation.install_retryable_failure","The panel could not confirm that {component} was installed. Reload this page, then try again if the new version is not there.":"install.presentation.component_not_present","backup-catalog-changed-selection-unchanged":"install.restore.profiles_incomplete","Restoring the device profiles stopped part way; the profile in use was not changed.":"install.presentation.backup_import_partial_selection_unchanged","backup-restored-selection-unchanged":"install.presentation.backup_restored_selection_unchanged","backup-restored-selection-staged":"install.presentation.backup_restored_selection_staged","backup-selection-restore-failed":"install.presentation.backup_selection_restore_failed","This panel could not save the change to the device profile in this backup. It keeps using its current profile. Try the restore again.":"install.presentation.backup_import_selection_stage_failed","The device profiles in this backup were saved, but this panel could not switch to the one the backup uses. It keeps using its current profile. Try the restore again.":"install.presentation.backup_restore_rejected_before_mutation","destructive-operation-in-progress":"profiles.result.destructive-operation-in-progress","profile-restart-unavailable":"profiles.result.profile-restart-unavailable","profile-activation-abort-persist-failed":"profiles.result.profile-activation-abort-persist-failed","companion-unsupported-package":"install.presentation.companion_unsupported_package","companion-payload-invalid":"install.presentation.companion_payload_invalid","companion-helper-busy":"install.presentation.companion_helper_busy","companion-marker-failed":"install.presentation.companion_marker_failed","companion-urls-repaired":{"stem":"install.companion.urls_repaired","selector":"count"},"companion-owner-restored":"install.presentation.companion_owner_restored","companion-relaunch-unconfirmed":"install.presentation.companion_relaunch_unconfirmed","companion-prior-files-retained":"install.presentation.companion_prior_files_retained","companion-rollback-failed":"install.presentation.companion_rollback_failed","companion-helper-unavailable":"install.presentation.companion_helper_unavailable","companion-rejected-before-commit":"install.presentation.companion_rejected_before_commit","companion-indeterminate":"install.presentation.companion_indeterminate","restore-passphrase-required":"install.presentation.restore_passphrase_required","This backup is encrypted. Enter its passphrase, then choose the backup again.":"install.presentation.restore_passphrase_or_bundle_invalid","The panel could not open this backup with that passphrase. Nothing was changed. Enter the passphrase again, then choose the backup again; if it still fails, the file may be damaged.":"install.presentation.restore_not_panel_backup","restore-schema-missing":"install.restore.backup_unreadable","Panel Assistant could not read all of this backup, so nothing was changed. If the backup came from a newer version, update Panel Assistant on this panel and try again. Otherwise, choose a different backup.":"install.restore.backup_unreadable","Panel Assistant could not read all of this backup, so nothing was changed. If the backup came from a newer version, update Panel Assistant on this panel and try again. Otherwise, choose a different backup.":"install.presentation.restore_config_invalid","This panel cannot use some of the settings in this backup, so nothing was changed. If the backup came from a newer version, update Panel Assistant on this panel and try again. Otherwise, choose a different backup.":"install.presentation.restore_legacy_too_large","This backup is in an older format and is too large for the panel to restore. Nothing was changed. Update Panel Assistant on the panel it came from, download a new backup there, then choose that one.":"install.restore.backup_unreadable","Panel Assistant could not read all of this backup, so nothing was changed. If the backup came from a newer version, update Panel Assistant on this panel and try again. Otherwise, choose a different backup.":"install.restore.backup_unreadable","Panel Assistant could not read all of this backup, so nothing was changed. If the backup came from a newer version, update Panel Assistant on this panel and try again. Otherwise, choose a different backup.":"install.restore.backup_unreadable","Panel Assistant could not read all of this backup, so nothing was changed. If the backup came from a newer version, update Panel Assistant on this panel and try again. Otherwise, choose a different backup.":"install.restore.backup_unreadable","Panel Assistant could not read all of this backup, so nothing was changed. If the backup came from a newer version, update Panel Assistant on this panel and try again. Otherwise, choose a different backup.":"install.restore.backup_unreadable","Panel Assistant could not read all of this backup, so nothing was changed. If the backup came from a newer version, update Panel Assistant on this panel and try again. Otherwise, choose a different backup.":"install.restore.backup_unreadable","Panel Assistant could not read all of this backup, so nothing was changed. If the backup came from a newer version, update Panel Assistant on this panel and try again. Otherwise, choose a different backup.":"install.restore.backup_unreadable","Panel Assistant could not read all of this backup, so nothing was changed. If the backup came from a newer version, update Panel Assistant on this panel and try again. Otherwise, choose a different backup.":"install.presentation.restore_entity_owner_missing","restore-app-state-invalid":"install.restore.backup_unreadable","Panel Assistant could not read all of this backup, so nothing was changed. If the backup came from a newer version, update Panel Assistant on this panel and try again. Otherwise, choose a different backup.":"install.restore.backup_unreadable","Panel Assistant could not read all of this backup, so nothing was changed. If the backup came from a newer version, update Panel Assistant on this panel and try again. Otherwise, choose a different backup.":"install.restore.backup_unreadable","Panel Assistant could not read all of this backup, so nothing was changed. If the backup came from a newer version, update Panel Assistant on this panel and try again. Otherwise, choose a different backup.":"install.presentation.restore_profile_catalog_not_restorable","This panel cannot use the device profiles in this backup, so nothing was changed. If the backup came from a newer version, update Panel Assistant on this panel and try again. Otherwise, choose a different backup.":"install.presentation.restore_companion_helper_required","status-webview-old":"install.presentation.status_webview_old","status-no-renderer":"install.presentation.status_no_renderer","This panel has no dashboard to show yet — it does not have your Home Assistant address. Set it in Configure → Home Assistant connection.":"install.presentation.status_update_available","status-schema-rollback":"install.presentation.status_schema_rollback","status-builtin-renderer-retries-stopped":"install.presentation.status_builtin_renderer_retries_stopped","status-external-renderer-crash-loop":"install.presentation.status_external_renderer_crash_loop","status-companion-url-missing":{"stem":"install.status.companion_url_missing","selector":"count"},"status-companion-probe-failed":"install.presentation.status_companion_probe_failed","status-zigbee-contained":"install.presentation.status_zigbee_contained","status-zigbee-containment-incomplete":"install.presentation.status_zigbee_containment_incomplete","status-zigbee-runaway":"install.presentation.status_zigbee_runaway","status-zigbee-high-cpu":"install.presentation.status_zigbee_high_cpu","status-zigbee-not-joined":"install.presentation.status_zigbee_not_joined","status-zigbee-legacy-watchdog":"install.presentation.status_zigbee_legacy_watchdog","status-storage-warning":"install.presentation.status_storage_warning","Storage is running low — the panel still works, but updates may not fit. Remove apps you no longer need from the panel. Panel Assistant already clears its own temporary files once a day.":"install.presentation.status_storage_critical","Storage is almost full — settings changes and updates may fail. Remove apps you no longer need from the panel, then press Run health audit on the Install tab. Panel Assistant already clears its own temporary files once a day.":"install.presentation.status_power_at_risk","This panel may go to sleep when its screen turns off — Home Assistant would then lose contact with it.":"install.presentation.status_power_caution","Only one of two protections is keeping this panel reachable while its screen is off — it works now, but has no fallback.":"install.presentation.status_power_unknown","Panel Assistant could not check whether this panel stays reachable while its screen is off — Android did not report all its power settings.":"runtime.mdns.not_running","Panel discovery is off — Home Assistant may not find this panel. The dashboard is not affected. Run the health audit again in a minute. If this message is still there, restart the panel.":"runtime.mdns.stale_address","status-mdns-unresponsive":{"stem":"runtime.mdns.unresponsive","selector":"attempts"},"status-mdns-recovering":"runtime.mdns.recovering","install-helper-unreachable":"install.presentation.install_helper_unreachable","The panel's helper did not answer, so nothing was installed. Try again in a minute.":"install.presentation.backup_selection_profile_unusable","The device profile in this backup cannot be used on this panel, which keeps its current profile. To copy only the settings, use Export settings on the panel the backup came from, then Import settings… here.":"install.presentation.restore_not_started","The restore did not start because the panel could not write to its storage. Nothing was restored. Use Run health audit on this page to check the storage, then try again.":"install.presentation.restore_interrupted","An earlier restore did not finish on this panel. Some settings or panel state from the backup may be missing. Restore the same backup again.":"install.presentation.restore_settings_pending","The backup was restored, but some settings are still waiting to be applied. The lines below name them. The panel applies them by itself when it can.":"install.presentation.restore_completed_with_skips","The backup was restored, except for some items this panel did not use. The lines below give the details. Check Configure for any setting you still need.":"install.presentation.status_dashboard_app_missing","The chosen dashboard app is not installed — this panel has no dashboard to show. Install the app, or choose another Dashboard app in Configure → Dashboard.":"install.presentation.status_storage_database_large","Panel Assistant's database has grown large — the panel still works, and it tidies the database by itself once a day. If this notice is still here in two days, download the Diagnostics dump from the Dashboard tab and open an issue on GitHub.":"install.presentation.status_storage_failure_full","The panel ran out of storage while saving — recent changes may be missing. Remove apps you no longer need from the panel, then press Run health audit on the Install tab. After that, check your latest settings change.":"install.presentation.status_storage_failure_access","The panel had trouble reading or writing its database — recent changes may be missing. Download a backup under Backup & restore on the Install tab. If this notice stays, download the Diagnostics dump from the Dashboard tab and open an issue on GitHub.":"install.presentation.status_storage_failure_corruption","The panel's database reports damage — some settings or history may be missing or wrong. Download a backup under Backup & restore on the Install tab. Then download the Diagnostics dump from the Dashboard tab and open an issue on GitHub.":"install.presentation.status_storage_failure_busy","The panel's database was too busy to finish a task — a recent change may be missing. The panel checks again by itself within a minute. If this notice stays, check your latest settings change and save it again.":"runtime.ha_time.zone","This panel uses the timezone {zone} but Home Assistant uses {ha_zone}, and the panel could not change it automatically. On the panel, open Android Settings and choose the right timezone.":"runtime.ha_time.clock"});
  var PARAMS = Object.freeze({"operation-working":{"required":["owner"]},"restore-completed-with-state":{"required":["count"]},"package-uninstalled":{"required":["package"]},"package-uninstall-failed":{"required":["package"],"raw":true},"managed-release-unresolved":{"required":["component","channel"]},"managed-apk-missing":{"required":["component","version"]},"managed-up-to-date":{"required":["component","current"]},"managed-install-committed":{"required":["component","version"]},"managed-update-committed":{"required":["component","version"]},"managed-downgrade-committed":{"required":["component","version"]},"managed-pinned":{"required":["component","current","latest","cap"]},"managed-safety-cap-refused":{"required":["component","version","cap"]},"managed-manual-downgrade-required":{"required":["component","current","cap"]},"managed-play-managed":{"required":["component"]},"install-no-permitted-route":{"required":["component"]},"install-awaiting-confirmation":{"required":["component"]},"install-download-too-large":{"required":["component"],"raw":true},"install-insufficient-storage":{"required":["component"],"raw":true},"install-staging-failed":{"required":["component"]},"install-download-failed":{"required":["component"],"raw":true},"install-deferred-saving-state":{"required":["component"]},"install-guard-db-owned":{"required":["component"]},"install-durable-rejection":{"required":["component"],"optional":["install_reason"],"raw":true},"install-retryable-failure":{"required":["component"],"optional":["install_reason"],"raw":true},"companion-urls-repaired":{"required":["count"]},"status-webview-old":{"required":["current_engine","target_chromium"],"optional":["guide_url"]},"status-update-available":{"required":["component","current","latest","release_url"]},"status-schema-rollback":{"required":["from_schema","to_schema"]},"status-companion-url-missing":{"required":["count"]},"status-storage-warning":{"optional":["usable_bytes","total_bytes","used_percent","database_bytes","wal_bytes"]},"status-storage-critical":{"optional":["usable_bytes","total_bytes","used_percent","database_bytes","wal_bytes"]},"status-mdns-stale-address":{"required":["bound_ip","lan_ip"]},"status-mdns-unresponsive":{"required":["attempts","reason_code"]},"status-mdns-recovering":{"required":["reason_code"]},"restore-archive-entries-invalid":{"raw":true},"restore-archive-metadata-invalid":{"raw":true},"restore-app-state-invalid":{"raw":true},"restore-companion-section-invalid":{"raw":true},"restore-config-missing":{"raw":true},"restore-schema-missing":{"raw":true},"restore-entity-object-invalid":{"raw":true},"restore-entity-state-invalid":{"raw":true},"restore-profile-archive-invalid":{"raw":true},"restore-profile-catalog-invalid":{"raw":true},"restore-profiles-object-invalid":{"raw":true},"restore-state-object-invalid":{"raw":true},"install-helper-unreachable":{"required":["component"]},"status-storage-database-large":{"optional":["usable_bytes","total_bytes","used_percent","database_bytes","wal_bytes"]},"status-storage-failure-full":{"optional":["usable_bytes","total_bytes","used_percent","database_bytes","wal_bytes"]},"status-storage-failure-access":{"optional":["usable_bytes","total_bytes","used_percent","database_bytes","wal_bytes"]},"status-storage-failure-corruption":{"optional":["usable_bytes","total_bytes","used_percent","database_bytes","wal_bytes"]},"status-storage-failure-busy":{"optional":["usable_bytes","total_bytes","used_percent","database_bytes","wal_bytes"]},"status-ha-time-zone":{"required":["zone","ha_zone"]},"status-ha-time-clock":{"required":["minutes"]}});
  // Refusals the panel sends by code, each with its own whole message: code -> [catalogue key, English].
  var REST_API_OFF = ['install.shared.rest_api_off', 'Changes from this page are switched off on this panel, so nothing was changed. Open the panel from Panel Assistant in the Home Assistant sidebar and try again there.'];
  var COMPONENT_REFUSED = Object.freeze({
    'uncomparable-version': ['install.component_status.uncomparable_version', 'The panel could not compare that version with the installed Home Assistant Companion, so it was not installed. Nothing was changed. Update Home Assistant Companion the same way it was installed.'],
    'downgrade-refused': ['install.component_status.downgrade_refused', 'This version is older than the installed Home Assistant Companion, so it cannot be installed here. Choose a newer version.']
  });
  var APK_REFUSED = Object.freeze({
    'rest_api_off': REST_API_OFF,
    'disabled': ['install.apk_status.disabled', 'APK install is switched off on this panel, so nothing was installed. Turn “Enable APK install on this panel” off and on again above, then try again.'],
    'no-root': ['install.apk_status.no_root', 'Panel Assistant cannot install apps on this panel at the moment, so nothing was installed. Wait a minute, reload this page, then try again.'],
    'panel-confirmation-unavailable': ['install.apk_status.panel_confirmation_unavailable', 'Panel Assistant cannot ask Android to install this app, so nothing was installed. In Android settings on the panel, allow Panel Assistant to install unknown apps, then try again. Some managed panels do not allow this at all.'],
    'invalid-url': ['install.apk_status.invalid_url', 'The panel cannot use this link. Paste the whole link, starting with https://, then try again.'],
    'upload-busy': ['install.apk_status.upload_busy', 'Another APK is still being uploaded to this panel, so this one was not accepted. Try again in a few minutes.'],
    'stopping': ['install.apk_status.stopping', 'The panel stopped handling this APK before it was ready, so nothing was installed. Wait a minute, reload this page, then try again.'],
    'upload-staging-failed': ['install.apk_status.upload_staging_failed', 'The panel could not save this APK to its storage, so nothing was installed. Try again. If it keeps failing, use Send to the developer on the Dashboard tab.'],
    'insufficient-storage': ['install.apk_status.insufficient_storage', 'There is not enough free space on the panel for this APK, so nothing was installed. Remove an app you no longer need from the panel, then try again.'],
    'too-large': ['install.apk_status.upload_too_large', 'This APK is larger than the panel accepts, so nothing was installed. Look for a smaller version of the app.'],
    'upload-too-large': ['install.apk_status.upload_too_large', 'This APK is larger than the panel accepts, so nothing was installed. Look for a smaller version of the app.'],
    'fetch-too-large': ['install.apk_status.upload_too_large', 'This APK is larger than the panel accepts, so nothing was installed. Look for a smaller version of the app.'],
    'upload-timeout': ['install.apk_status.upload_timeout', 'The upload took too long, so the panel stopped it. Nothing was installed. Check the panel\'s network connection, then choose the APK again.'],
    'fetch-timeout': ['install.apk_status.fetch_timeout', 'The download stalled or took too long, so the panel stopped it. Nothing was installed. Try again in a few minutes.'],
    'fetch-failed': ['install.apk_status.fetch_failed', 'The panel could not download this link, so nothing was installed. Open the link in your browser. If it downloads an APK, use Choose APK… to upload that file instead.'],
    'not-an-apk': ['install.apk_status.not_an_apk', 'The panel could not read this file as an APK, so nothing was installed. Check that it is the app\'s APK, or a direct link to it, then try again.'],
    'webview-provider-unknown': ['install.apk_status.webview_unknown', 'The panel could not check its current Android System WebView, so nothing was installed. Try again in a minute.'],
    'webview-installer-unknown': ['install.apk_status.webview_unknown', 'The panel could not check its current Android System WebView, so nothing was installed. Try again in a minute.'],
    'webview-play-managed': ['install.apk_status.webview_play_managed', 'Google Play manages Android System WebView on this panel, so nothing was installed. Update it in the Play Store on the panel.'],
    'webview-downgrade': ['install.apk_status.webview_downgrade', 'This panel already has this version of Android System WebView or a newer one, so nothing was installed. There is nothing to do.'],
    'webview-different-provider': ['install.apk_status.webview_unsuitable', 'The panel could not confirm that this file is a suitable update for its Android System WebView, so nothing was installed. If there is an update for this panel, Home Assistant shows it in Settings → Updates.'],
    'webview-signer-mismatch': ['install.apk_status.webview_unsuitable', 'The panel could not confirm that this file is a suitable update for its Android System WebView, so nothing was installed. If there is an update for this panel, Home Assistant shows it in Settings → Updates.'],
    'webview-unsupported-sdk': ['install.apk_status.webview_unsuitable', 'The panel could not confirm that this file is a suitable update for its Android System WebView, so nothing was installed. If there is an update for this panel, Home Assistant shows it in Settings → Updates.'],
    'webview-unsupported-abi': ['install.apk_status.webview_unsuitable', 'The panel could not confirm that this file is a suitable update for its Android System WebView, so nothing was installed. If there is an update for this panel, Home Assistant shows it in Settings → Updates.'],
    'webview-version-unknown': ['install.apk_status.webview_unsuitable', 'The panel could not confirm that this file is a suitable update for its Android System WebView, so nothing was installed. If there is an update for this panel, Home Assistant shows it in Settings → Updates.']
  });
  var RESTORE_OUTCOME = Object.freeze({"succeeded":"install.restore_outcome.succeeded","partial":"install.restore_outcome.partial","failed":"install.restore_outcome.failed","skipped":"install.restore_outcome.skipped","rolled_back":"install.restore_outcome.rolled_back","put back as it was":"install.restore_outcome.rollback_failed"});
  var RADIO_JOIN = Object.freeze({"cancelled":"install.radio_join.cancelled","stopped before it finished":"install.radio_join.send_failed","waiting":"install.radio_join.waiting","not_received":"install.radio_join.not_received","no_reply":"install.radio_join.no_reply","searching":"install.radio_join.searching","search_ended":"install.radio_join.search_ended","joined":"install.radio_join.joined","unobserved":"install.radio_join.unobserved"});
  var RADIO_JOIN_RADIO = Object.freeze({"not_captured":"install.radio_join_radio.not_captured","not_answering":"install.radio_join_radio.not_answering","refused":"install.radio_join_radio.refused","on_a_network":"install.radio_join_radio.on_a_network","scanned":"install.radio_join_radio.scanned","quiet":"install.radio_join_radio.quiet"});
  var RADIO_STATE = Object.freeze({"off":"install.radio_state.off","starting":"install.radio_state.starting","healthy":"install.radio_state.healthy","degraded_unjoined":"install.radio_state.degraded_unjoined","degraded_high_cpu":"install.radio_state.degraded_high_cpu","runaway":"install.radio_state.runaway","contained":"install.radio_state.contained","containment_failed":"install.radio_state.containment_failed","unknown":"install.radio_state.unknown"});
  var RESTORE_REFUSED = Object.freeze({
    'rest_api_off': REST_API_OFF,
    'insufficient-storage': ['install.backup.dynamic.restore_no_space', 'This panel does not have enough free space to restore this backup. Nothing was changed. Free some space on the panel, then choose the file again.'],
    'bundle-too-large': ['install.backup.dynamic.restore_too_large', 'This file is larger than any backup this panel can restore. Nothing was changed. Choose a file made with Download backup.'],
    'bundle-timeout': ['install.config_import_status.timeout', 'The file took too long to reach the panel. Nothing was changed. Choose the file again, on a faster connection if you can.']
  });
  var IMPORT_REFUSED = Object.freeze({
    'stale-preview': ['install.backup.dynamic.import_changed', 'Import not applied: panel settings changed after the preview. Preview the file again.'],
    'too-large': ['install.config_import_status.too_large', 'This file is larger than the panel accepts for settings. Nothing was changed. Choose a file made with Export settings.'],
    'timeout': ['install.config_import_status.timeout', 'The file took too long to reach the panel. Nothing was changed. Choose the file again, on a faster connection if you can.'],
    'bad-bundle': ['install.config_import_status.bad_bundle', 'This file is not a settings export that this panel can read. Nothing was changed. Choose a file made with Export settings.'],
    'wrong-kind-or-schema': ['install.config_import_status.bad_bundle', 'This file is not a settings export that this panel can read. Nothing was changed. Choose a file made with Export settings.'],
    'rejected': ['install.config_import_status.rejected', 'The panel did not accept the settings in this file. Nothing was changed. The details below say why; correct them or choose another file.'],
    'error': ['install.config_import_status.error', 'The panel could not apply the imported settings. Reload this page and check them in Configure before you import the file again.'],
    'database-compatibility-refused': ['install.config_import_status.database_compatibility_refused', 'The panel did not accept this import, so nothing was changed. The reason is below. If another operation is running, try again when it finishes.']
  });
  var CONFIG_IMPORT_STATUS = Object.freeze({"applied":"install.config_import_status.applied","partial":"install.config_import_status.partial","dry_run":"install.config_import_status.dry_run","no-op":"install.config_import_status.no_op","restored":"install.config_import_status.restored"});
  var COMPONENT_LABEL = Object.freeze({paneld:'Panel Assistant',companion:'Home Assistant Companion',webview:'System WebView',apk:'APK'});
  // Reasons the package installer names for a failed install, where one has its own message.
  var INSTALL_REASON = Object.freeze({'signature_mismatch':'install.failure_reason.signature_mismatch','The copy of this app already on the panel has a different signature, so Android will not replace it. Nothing was changed. You can keep using the installed app.':'install.failure_reason.version_downgrade','A newer version of this app is already installed, and Android will not replace it with an older one. Nothing was changed. Keep the installed version, or choose a newer one.':'install.presentation.install_insufficient_storage','daemon_busy':'install.progress.operation_busy'});
  var POWER_PRESENTATION_STATE = Object.freeze({'status-power-at-risk':'at_risk','status-power-caution':'caution','status-power-unknown':'unknown'});
  function closedToken(table, value) {
    var raw = String(value == null ? '' : value), key = table[raw];
    return key && localized(key) ? t(key, raw) : raw;
  }
  // InstallPresentation admits every parameter by name on the server; only the link target is checked
  // again here, where it becomes an href.
  function validParam(name, value) {
    if (typeof value !== 'string' || value.length > 512) return false;
    if (name === 'release_url' || name === 'guide_url') { try { return new URL(value).protocol === 'https:'; } catch (_) { return false; } }
    return true;
  }
  function envelopeBytes(value) {
    try {
      var json = JSON.stringify(value);
      if (typeof TextEncoder === 'function') return new TextEncoder().encode(json).length;
      return encodeURIComponent(json).replace(/%[0-9A-F]{2}|./g, 'x').length;
    } catch (_) { return 2049; }
  }
  function presentation(envelope, compatibility) {
    var fallback = String(compatibility == null ? '' : compatibility);
    if (!envelope || typeof envelope !== 'object' || Array.isArray(envelope) || Object.keys(envelope).sort().join(',') !== 'code,params') return { text: fallback, fallback: true };
    var code = envelope.code, params = envelope.params;
    if (typeof code !== 'string' || code.length > 64 || !/^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(code) || !own.call(PRESENTATIONS, code)) return { text: fallback, fallback: true };
    if (!params || typeof params !== 'object' || Array.isArray(params) || Object.keys(params).length > 8 || envelopeBytes(envelope) > 2048) return { text: fallback, fallback: true };
    var rule = PARAMS[code] || {}, required = rule.required || [], optional = rule.optional || [], names = Object.keys(params);
    if (required.some(function (name) { return !own.call(params, name); }) || names.some(function (name) { return required.indexOf(name) < 0 && optional.indexOf(name) < 0; }) || names.some(function (name) { return !validParam(name, params[name]); })) return { text: fallback, fallback: true };
    var keySpec = PRESENTATIONS[code], key = keySpec;
    if (typeof keySpec === 'object') {
      key = window.HaI18n.pluralKey(keySpec.stem, params[keySpec.selector]);
      if (key === null) key = keySpec.stem + (Number(params[keySpec.selector]) === 1 ? '.one' : '.other'); // not translated yet
    } else if (own.call(INSTALL_REASON, params.install_reason)) key = INSTALL_REASON[params.install_reason];
    if (code === 'install-awaiting-confirmation' && params.component === 'apk') {
      var tapKey = 'install.apk.awaiting_panel_tap';
      return { text: t(tapKey, 'Tap Install on the panel to install this APK.'), fallback: false, english: !localized(tapKey) };
    }
    var displayParams = Object.assign({}, params);
    if (own.call(displayParams, 'component')) displayParams.component = COMPONENT_LABEL[displayParams.component];
    return { text: t(key, fallback, displayParams), fallback: false, english: !localized(key), rawEvidence: !!rule.raw, compatibility: fallback };
  }
  // A message that is not translated yet reads in the catalogue's English.
  function markLanguage(node, value) {
    if (value.english) node.setAttribute('lang', 'en'); else node.removeAttribute('lang');
  }
  function setPresented(node, envelope, compatibility) {
    if (!node) return;
    var value = presentation(envelope, compatibility);
    markLanguage(node, value);
    if (value.fallback) {
      node.textContent = value.text;
      if (locale !== 'en') node.setAttribute('lang', 'en');
    } else if (value.rawEvidence && value.compatibility && value.compatibility !== value.text && typeof document.createTextNode === 'function') {
      node.textContent = '';
      var controlled = document.createElement('span'); controlled.textContent = value.text; node.appendChild(controlled);
      node.appendChild(document.createTextNode(' — '));
      var evidence = document.createElement('span'); evidence.className = 'install-raw-evidence'; evidence.setAttribute('lang', 'en'); evidence.textContent = value.compatibility; node.appendChild(evidence);
    } else if (envelope && envelope.code === 'status-update-available' && envelope.params && envelope.params.release_url && value.text.indexOf(envelope.params.release_url) >= 0 && typeof document.createTextNode === 'function') {
      var releaseUrl = envelope.params.release_url, parts = value.text.split(releaseUrl);
      node.textContent = ''; node.appendChild(document.createTextNode(parts.shift()));
      var link = document.createElement('a'); link.href = releaseUrl; link.textContent = releaseUrl; node.appendChild(link);
      node.appendChild(document.createTextNode(parts.join(releaseUrl)));
    } else node.textContent = value.text;
  }
  function appendEnglishEvidence(node, text, separator) {
    if (!node || text == null || text === '' || typeof document.createElement !== 'function') return;
    if (separator) node.appendChild(document.createTextNode(separator));
    var evidence = document.createElement('span');
    evidence.className = 'install-raw-evidence'; evidence.setAttribute('lang', 'en'); evidence.textContent = String(text);
    node.appendChild(evidence);
  }
  function renderPresentedEvidence(node, envelope, compatibility) {
    if (!node) return;
    var exact = String(compatibility == null ? '' : compatibility), value = presentation(envelope, exact);
    markLanguage(node, value); node.textContent = '';
    if (value.fallback) appendEnglishEvidence(node, exact, '');
    else {
      var controlled = document.createElement('span'); controlled.textContent = value.text; node.appendChild(controlled);
      if (value.rawEvidence && exact && exact !== value.text) appendEnglishEvidence(node, exact, ' — ');
    }
  }
  function renderFailure(node, key, fallback, diagnostic) {
    if (!node) return;
    node.removeAttribute('lang'); node.textContent = '';
    var controlled = document.createElement('span'); controlled.textContent = t(key, fallback); node.appendChild(controlled);
    appendEnglishEvidence(node, diagnostic, ' ');
  }
  function show(node, text) { if (node) { node.removeAttribute('lang'); node.textContent = text; } }
  // One refusal from its table entry; an unknown code follows the general sentence as evidence.
  function renderRefusal(node, table, code, general, detail) {
    var known = own.call(table, code) ? table[code] : null;
    if (known) renderFailure(node, known[0], known[1], detail); else renderFailure(node, general[0], general[1], detail || code);
  }
  function installCardHref(fragment) {
    var params = new URLSearchParams(location.search), supported = (window.HaI18n && window.HaI18n.locales) || [];
    var explicit = params.get('lang');
    if (supported.indexOf(explicit) < 0) return 'install' + fragment;
    return 'install?lang=' + encodeURIComponent(explicit) + fragment;
  }
  function powerAction(advisory) {
    if (advisory.repair_available === true) {
      if (advisory.repair_capability === 'direct_root') return 'runtime.power_safety.action.repair_direct';
      if (advisory.repair_capability === 'degraded') return 'runtime.power_safety.action.repair_degraded';
      return 'runtime.power_safety.action.repair_limited';
    }
    if (advisory.acknowledged === true) return 'runtime.power_safety.action.acknowledged';
    if (advisory.acknowledge_available === true) return 'runtime.power_safety.action.acknowledgeable';
    return 'runtime.power_safety.action.manual';
  }
  function renderPowerWarning(node, envelope, compatibility, advisory) {
    var expected = envelope && POWER_PRESENTATION_STATE[envelope.code];
    if (!expected || !advisory || typeof advisory !== 'object' || Array.isArray(advisory) || advisory.state !== expected || advisory.warning !== true) return false;
    var value = presentation(envelope, compatibility);
    if (value.fallback) return false;
    node.textContent = '';
    var controlled = document.createElement('span'); controlled.textContent = value.text; markLanguage(controlled, value); node.appendChild(controlled);
    // Every runtime message is on this page; the panel's own English stands in if one is not.
    var action = powerAction(advisory), next = document.createElement('span');
    next.textContent = t(action, String(advisory.action || '')); markLanguage(next, { english: !localized(action) });
    node.appendChild(document.createTextNode(' ')); node.appendChild(next);
    return true;
  }
  var NOTICE_SEVERITIES = { action_needed: 1, warning: 1, working: 1, update: 1, note: 1, unavailable: 1, resolved: 1 };
  var NOTICE_GLYPH = /^\s*[⛔⚠ℹ⬆⟳🔒✓]\uFE0F?\s*/u;
  // The legacy advisory copy still opens with a glyph; the row's severity word replaces it.
  function stripGlyph(node) {
    var walker = document.createTreeWalker(node, NodeFilter.SHOW_TEXT), text;
    while ((text = walker.nextNode())) {
      if (!text.nodeValue.trim()) continue;
      text.nodeValue = text.nodeValue.replace(NOTICE_GLYPH, '');
      return;
    }
  }
  function renderWarnings(node, warnings, overlays, powerSafety, severities) {
    var validOverlay = Array.isArray(overlays) && overlays.length === warnings.length && overlays.length <= 11;
    var validSeverity = Array.isArray(severities) && severities.length === warnings.length;
    node.textContent = '';
    warnings.forEach(function (legacy, index) {
      var severity = validSeverity && own.call(NOTICE_SEVERITIES, severities[index]) ? severities[index] : 'warning';
      var notice = window.HaNotice.row(severity, '', '');
      var row = notice.querySelector('.notice-text');
      var envelope = validOverlay ? overlays[index] : null;
      var value = presentation(envelope, legacy);
      if (own.call(POWER_PRESENTATION_STATE, envelope && envelope.code)) {
        if (!renderPowerWarning(row, envelope, legacy, powerSafety)) { row.setAttribute('lang', 'en'); row.innerHTML = String(legacy == null ? '' : legacy); }
      } else if (!value.fallback) {
        setPresented(row, envelope, legacy);
        if (envelope && envelope.code === 'status-webview-old' && envelope.params &&
            typeof envelope.params.guide_url === 'string' && /^https:\/\//.test(envelope.params.guide_url)) {
          var guide = document.createElement('a');
          guide.href = envelope.params.guide_url;
          guide.target = '_blank';
          guide.rel = 'noopener';
          guide.textContent = t('dashboard.banner.webview_old.update_action', 'Update steps');
          row.appendChild(document.createTextNode(' '));
          row.appendChild(guide);
        }
      } else { row.setAttribute('lang', 'en'); row.innerHTML = String(legacy == null ? '' : legacy); }
      stripGlyph(row);
      node.appendChild(notice);
    });
  }
  // Shared only as a frozen renderer so browser tests and future Install-owned fragments exercise the
  // same fail-closed contract rather than copying validation logic.
  window.HaPaneldInstallPresentation = Object.freeze({ present: presentation, set: setPresented, renderRestoreResult: renderRestoreResult });
  var scheduleInstallColumnAlignment = function () {};
  var installCardMemoryReady = false, installInitialLoadsComplete = false;
  var msg = function (t) {
    var e = document.getElementById('comp-msg');
    if (e && e.textContent !== t) { e.textContent = t; scheduleInstallColumnAlignment(); }
  };
  var msgPresented = function (envelope, fallback) {
    var e = document.getElementById('comp-msg');
    if (e) { setPresented(e, envelope, fallback); scheduleInstallColumnAlignment(); }
  };
  var row = function (name) { return document.querySelector('.comprow[data-name="' + name + '"]'); };
  function markVersionGeometryValid() {
    if (installInitialLoadsComplete && !installCardMemoryReady) { installCardMemoryReady = true; scheduleInstallColumnAlignment(); }
  }

  var transport = window.PaneldTransport;
  // The name a download is saved under. The LAN page names the panel in its header; the sidebar's page does
  // not, so there the panel is asked for it over the same connection the download came through.
  function downloadName() {
    var switcher = document.getElementById('pswitch'), named = switcher && switcher.dataset && switcher.dataset.selfName;
    if (named || !document.body.hasAttribute('data-ui-relay')) return Promise.resolve(named || document.title.split('·')[0]);
    return transport.request('config.values').then(function (reply) {
      var settings = reply.outcome === 'applied' && reply.result && reply.result.settings;
      return settings && typeof settings.friendly_name === 'string' ? settings.friendly_name : '';
    }, function () { return ''; });
  }
  function replyBody(reply) {
    var body = reply.result;
    if (typeof body === 'string') return { message: body.trim() };
    return body && typeof body === 'object' ? body : {};
  }
  // The sidebar reports a request the panel never answered as failed with no result.
  function lost(reply) { return reply.outcome === 'failed' && reply.result == null; }
  function api(op, args) {
    return transport.request(op, args).then(function (reply) { if (lost(reply)) throw new Error('no answer'); return replyBody(reply); });
  }

  // Follows install/status through the install family until the operation finishes; gives up when the
  // panel stays unreachable for lostAfterMs.
  function watchInstall(onRunning, onDone, onLost, lostAfterMs) {
    var lost = null;
    var handle = transport.subscribe('install', function (value, state) {
      if (state !== 'known') {
        if (!lost) lost = setTimeout(function () { handle.close(); onLost(); }, lostAfterMs);
        return;
      }
      if (lost) { clearTimeout(lost); lost = null; }
      var d = (value && value['install.status']) || {};
      if (d.running) { onRunning(d); return; }
      handle.close(); onDone(d);
    });
  }

  // Release metadata comes from the GitHub API. Keep link navigation on GitHub HTTPS even if an
  // upstream response is malformed or replaced; package/signer checks remain the install boundary.
  function safeGithubUrl(value) {
    try {
      var parsed = new URL(value);
      return parsed.protocol === 'https:' && parsed.hostname.toLowerCase() === 'github.com' ? parsed.href : '';
    } catch (_) { return ''; }
  }

  function setSafeLink(link, value, visibleProperty, visibleValue, hiddenValue) {
    if (!link) return;
    var safe = safeGithubUrl(value);
    if (safe) {
      link.href = safe;
      link.style[visibleProperty] = visibleValue;
    } else {
      link.removeAttribute('href');
      link.style[visibleProperty] = hiddenValue;
    }
  }

  // Populate a component's version menu for the chosen channel, newest first. Pre-select the newest
  // installable release; fall back to the installed release only when the channel has no installable APK.
  // A narrow menu can clip a refused release's reason, so verChanged also shows it in full beside the menu.
  window.loadVersions = function (name) {
    var r = row(name); if (!r) return;
    var channelSelect = r.querySelector('.cchan'), chan = channelSelect ? channelSelect.value : '', vsel = r.querySelector('.cvsel');
    var installed = r.getAttribute('data-installed-version') || (r.querySelector('.cver') || {}).textContent || '';
    placeholder(vsel, t('install.shared.loading', 'loading…'));
    var versionArgs = { name: name };
    if (channelSelect) versionArgs.channel = chan;
    return api('install.versions', versionArgs).then(function (d) {
        var vs = d.versions;
        if (!Array.isArray(vs)) throw new Error('no version list');
        if (!vs.length) { placeholder(vsel, t('install.progress.no_versions', 'no versions found'), t('install.progress.no_versions_reason', 'The panel got no Home Assistant Companion versions from GitHub. Check that the panel can reach the internet, then reload this page. If it is online, try again later.')); verChanged(name); markVersionGeometryValid(); return true; }
        vsel.innerHTML = '';
        var firstInstallable = -1, installedIndex = -1;
        vs.forEach(function (v, i) {
          var o = document.createElement('option'), unavailable = '';
          if (!v.installable) {
            if (v.unavailableReason === 'above_panel_limit') unavailable = t('install.progress.above_panel_limit', '(not supported by this panel; limit {version})', { version: v.maxVersion || '' });
            else unavailable = t('install.progress.no_matching_asset', '(no compatible download)');
          }
          o.value = v.tag; o.textContent = v.version + (unavailable ? ' ' + unavailable : '');
          o.setAttribute('data-reason', unavailable);
          o.setAttribute('data-notes', v.notes || ''); o.setAttribute('data-installable', v.installable ? '1' : '0');
          o.setAttribute('data-action', presentation(v.presentations && v.presentations.action, v.action || 'Install').text);
          o.setAttribute('data-apk', v.apk || '');
          if (v.action === 'Downgrade') o.setAttribute('data-older', '1');
          if (firstInstallable < 0 && v.installable) firstInstallable = i;
          if (v.version === installed) installedIndex = i;
          vsel.appendChild(o);
        });
        vsel.selectedIndex = firstInstallable >= 0 ? firstInstallable : (installedIndex >= 0 ? installedIndex : 0);
        verChanged(name);
        markVersionGeometryValid();
        return true;
      }).catch(function () { installCardMemoryReady = false; placeholder(vsel, t('install.progress.check_failed', 'check failed'), t('install.shared.list_failed', 'This page could not get this list from the panel. Reload this page to try again.')); verChanged(name);
        if (window.CardSizeMemory) window.CardSizeMemory.invalidate('install-cards');return false; });
  };

  // The menu shows a status line as its only, valueless option while it has no releases to offer.
  function placeholder(vsel, text, reason) {
    vsel.textContent = '';
    var o = document.createElement('option'); o.value = ''; o.textContent = text; o.setAttribute('data-reason', reason || ''); vsel.appendChild(o);
  }

  function selectedVersion(r) {
    var o = r.querySelector('.cvsel').selectedOptions[0];
    return o && o.value ? o : null;
  }

  // Sync the reason, release-notes link + Install button to the currently-selected version.
  window.verChanged = function (name) {
    var r = row(name); if (!r) return;
    var o = selectedVersion(r);
    var notes = r.querySelector('.cnotes'), btn = r.querySelector('.cinstall'), dl = r.querySelector('.cdl'), why = r.querySelector('.cvreason');
    var url = o ? o.getAttribute('data-notes') : '', installable = o && o.getAttribute('data-installable') === '1';
    var older = btn && installable && o.hasAttribute('data-older'); // the panel refuses to install an older version
    if (why) {
      var shown = r.querySelector('.cvsel').selectedOptions[0]; // a status line has a reason too
      why.textContent = older ? t('install.component_status.downgrade_refused', 'This version is older than the installed Home Assistant Companion, so it cannot be installed here. Choose a newer version.') : (shown && shown.getAttribute('data-reason')) || '';
      why.hidden = !why.textContent;
    }
    setSafeLink(notes, url, 'visibility', 'visible', 'hidden');
    if (btn) {
      btn.textContent = o && !older ? (o.getAttribute('data-action') || t('install.components.install', 'Install')) : t('install.components.install', 'Install');
      btn.disabled = !(btn.getAttribute('data-root') === '1' && installable && !older);
    }
    // No-root panels render a Download link instead of the Install button (ha-paneld can't install
    // APKs without root): point it at the selected version's APK asset for a manual adb install -r.
    if (dl) {
      var apk = o ? o.getAttribute('data-apk') : '';
      setSafeLink(dl, installable ? apk : '', 'display', '', 'none');
    }
    scheduleInstallColumnAlignment();
  };

  // Install the selected version of a picker component.
  window.installSel = function (name, btn) {
    var r = row(name); if (!r) return;
    var o = selectedVersion(r);
    if (!o) return;
    start(name, { version: o.value }, btn);
  };

  // Single-action components (WebView heal, latest update/reinstall).
  window.installComp = function (name, action, btn) { start(name, { action: action }, btn); };

  // Shared: POST the install, then poll /install/status until done and reload so versions re-render.
  function start(name, extra, btn) {
    if (btn) btn.disabled = true;
    msg(t('install.progress.starting', 'Starting {component}…', { component: name }));
    var fields = { name: name };
    if (extra.action) fields.action = extra.action;
    if (extra.version) fields.version = extra.version;
    api('install.component', fields).then(function (d) {
        if (d.status === 'busy') { msg(t('install.progress.operation_busy', 'Another operation is running — try again shortly.')); if (btn) btn.disabled = false; return; }
        if (d.status !== 'started') {
          renderRefusal(document.getElementById('comp-msg'), d.error === 'rest_api_off' ? { rest_api_off: REST_API_OFF } : COMPONENT_REFUSED, d.error || d.status, ['install.progress.start_failed', 'This page could not confirm that the install started. Wait a minute, reload this page and check the installed version. If it has not changed, try again.']);
          scheduleInstallColumnAlignment(); if (btn) btn.disabled = false; return;
        }
        pollInstall(btn);
      }).catch(function () { msg(t('install.progress.start_failed', 'This page could not confirm that the install started. Wait a minute, reload this page and check the installed version. If it has not changed, try again.')); if (btn) btn.disabled = false; });
  }

  var INSTALL_COMMITTED = ['managed-install-committed', 'managed-update-committed', 'managed-downgrade-committed'];
  function pollInstall(btn) {
    // Transient loss (e.g. ha-paneld restarted itself after a self-update) is tolerated for two minutes.
    watchInstall(function (d) {
      var workingFallback = t('install.progress.working', '{component}: working…', { component: d.component || t('install.components.install', 'Install') }); msgPresented(d.presentation, workingFallback);
    }, function (d) {
      // Reloading would erase a failure. A panel that restarted during the install reports no result: reload to see.
      if ((d.presentation || d.message) && INSTALL_COMMITTED.indexOf(d.presentation && d.presentation.code) < 0) {
        msgPresented(d.presentation, d.message); if (btn) btn.disabled = false; return;
      }
      var result = presentation(d.presentation, d.message || 'done');
      var done = t('install.progress.done_reload', '{component}: {result} — reloading…', { component: d.component || t('install.components.install', 'Install'), result: result.text });
      if (result.rawEvidence && !result.fallback) msgPresented(d.presentation, d.message || 'done'); else msg(done);
      setTimeout(function () { location.reload(); }, 2000);
    }, function () { msg(t('install.progress.lost_contact_reload', 'This page stopped getting progress from the panel, so the result is not known. The panel may have finished or may still be working. Reload this page and check before you try again.')); }, 120000);
  }

  // Companion internal-URL repair (HA 2026.7 "Missing 'Host' header"): copy external_url into a blank
  // internal_url, then force-stop + relaunch the Companion.
  window.repairCompUrl = function (btn) {
    btn.disabled = true; var s = document.getElementById('cu-fix');
    if (s) s.textContent = t('install.progress.companion_repairing', 'Repairing + relaunching Home Assistant Companion…');
    transport.request('companion.repair_url', {}).then(function (reply) {
      var d = replyBody(reply);
      if (d.status === 'busy') { if (s) s.textContent = t('install.progress.operation_busy', 'Another operation is running — try again shortly.'); btn.disabled = false; return; }
      if (reply.outcome !== 'applied') throw new Error(d.message || d.error || reply.code || reply.outcome);
      if (s) setPresented(s, d.presentation, t('install.progress.companion_repair_started', 'Repair started. Home Assistant Companion may close and open again. Reload this page in a minute; if this warning is still here after a second reload, try again.'));
    }).catch(function () { if (s) s.textContent = t('install.progress.companion_repair_failed', 'This page could not confirm that the repair started. Reload this page in a minute. If the Repair internal URL button is still there, try again.'); btn.disabled = false; });
  };

  // On-demand health audit: force a fresh update check + re-probe, render the warnings inline.
  window.healthAudit = function (btn) {
    btn.disabled = true; var out = document.getElementById('audit-out');
    if (out) { out.textContent = ''; var checking = document.createElement('p'); checking.className = 'note'; checking.textContent = t('install.progress.audit_checking', 'Checking…'); out.appendChild(checking); scheduleInstallColumnAlignment(); }
    transport.request('status', { refresh: 1 }).then(function (reply) {
      var d = replyBody(reply), w = d.warnings;
      if (reply.outcome !== 'applied' || !Array.isArray(w)) throw reply; // no answer is not an all-clear
      if (!out) return;
      if (!w.length) { out.textContent = ''; var clean = document.createElement('p'); clean.className = 'note'; clean.textContent = '✓ ' + t('install.progress.audit_clean', 'No problems detected — this panel looks ready.'); out.appendChild(clean); }
      else { renderWarnings(out, w, d.warning_presentations, d.power_safety, d.warning_severities); }
      btn.disabled = false; scheduleInstallColumnAlignment();
    }).catch(function () {
      if (out) { out.textContent = ''; var failure = document.createElement('p'); failure.className = 'note'; failure.textContent = t('install.progress.audit_failed', 'The health audit did not finish, so problems may still be there. Try again, or reload this page if this keeps happening.'); out.appendChild(failure); }
      btn.disabled = false; scheduleInstallColumnAlignment();
    });
  };

  // --- APK upload (⚠ root/helper-installs an arbitrary APK; parse-then-confirm) ---
  var apkMsg = function (t) {
    var e = document.getElementById('apk-msg');
    if (e && e.textContent !== t) { e.textContent = t; scheduleInstallColumnAlignment(); }
  };

  window.apkAllow = function (cb) {
    apkMsg(''); // an earlier refusal no longer applies
    var ui = document.getElementById('apk-ui'); if (ui) ui.style.display = cb.checked ? '' : 'none';
    scheduleInstallColumnAlignment();
    transport.request('install.apk.allow', { on: cb.checked ? '1' : '0' }).then(function (reply) {
      if (reply.outcome !== 'applied') throw reply;
    }).catch(function (reply) {
      // Show what the panel still has, not what was asked for.
      cb.checked = !cb.checked; if (ui) ui.style.display = cb.checked ? '' : 'none';
      renderRefusal(document.getElementById('apk-msg'), { rest_api_off: REST_API_OFF }, replyBody(reply || {}).error, ['install.backup.dynamic.form_failed', 'The panel could not complete this change. Reload this page to see the current state.']);
      scheduleInstallColumnAlignment();
    });
  };

  // One counter across BOTH APK sources. Whichever the operator acted on last owns the preview, so a
  // slower earlier response can never paint itself over a newer action and offer a token that does not
  // belong to what the operator is looking at.
  var apkPreviewGeneration = 0;
  var apkFetchRequest = null;

  // Render the inspected identity + the Confirm-install button. Shared by both APK
  // sources so a fetched APK gets exactly the review an uploaded one does, from the same token.
  // Cancel sits beside Install because the identity shown here is the moment the operator learns they
  // picked the wrong file — the original report navigated Back here, and Back abandons the staged
  // file without releasing it.
  var UPLOAD_UNCONFIRMED = ['install.apk.dynamic.upload_failed_sentence', 'The panel did not confirm this upload. Nothing was installed. Check that the panel is connected and has free space, then choose the APK again.'];
  var FETCH_UNCONFIRMED = ['install.apk.dynamic.download_failed_sentence', 'The panel did not confirm this download. Nothing was installed. Check that the panel is on and connected, then press Fetch and inspect again.'];
  function renderApkProblem(prev, code, general) {
    if (!prev) return;
    prev.innerHTML = '<p class="note"></p>';
    // Several checks share one sentence here; the code after it tells support which one refused.
    renderRefusal(prev.firstChild, APK_REFUSED, code, general, /^webview-(different|signer|unsupported|version)/.test(code) ? code : '');
    scheduleInstallColumnAlignment();
  }
  function renderApkPreview(prev, d, general) {
    if (!prev) return;
    if (!d.ok) {
      renderApkProblem(prev, d.error, general);
      if (d.error === 'upload-busy') offerPendingDiscard(prev);
      return;
    }
    prev.innerHTML = '<table class="dt"><tr><th>' + esc(t('install.apk.dynamic.package', 'Package')) + '</th><td>' + esc(d.package) + '</td></tr>' +
      '<tr><th>' + esc(t('install.shared.version', 'Version')) + '</th><td>' + esc(d.version) + '</td></tr>' +
      '<tr><th>' + esc(t('install.apk.dynamic.signer', 'Signer SHA-256')) + '</th><td style="word-break:break-all">' + esc(d.signer) + '</td></tr></table>' +
      '<div style="display:flex;gap:8px;flex-wrap:wrap;margin-top:8px">' +
      '<button class="pbtn" data-token="' + esc(d.token) + '" onclick="apkInstall(this)">⬇ ' + esc(t('install.apk.dynamic.install', 'Install {package}', { package: d.package })) + '</button>' +
      (locale === 'en' ? '<button class="pbtn" data-token="' + esc(d.token) + '" onclick="apkDiscard(this)">✕ Cancel</button>' : '<button class="pbtn" data-token="' + esc(d.token) + '" onclick="apkDiscard(this)">✕ ' + esc(t('install.apk.dynamic.cancel', 'Cancel')) + '</button>') +
      '</div>' +
      '<p class="note">' + esc(t('install.apk.dynamic.wrong_apk', 'Wrong APK? Cancel deletes it from the panel — or just choose another file or link, which replaces it.')) + '</p>';
    scheduleInstallColumnAlignment();
  }

  // "upload-busy" can mean two different situations needing different actions: a transfer is still
  // arriving (wait), or an inspected upload is holding the slot (discard it). Ask the panel which,
  // and only offer "Discard pending upload" when there is actually something to discard.
  function offerPendingDiscard(prev) {
    var mine = apkPreviewGeneration;
    // A failed probe deliberately changes nothing: the busy text is already painted, and inventing a
    // discard offer without knowing something is staged is the dishonesty this probe exists to avoid.
    api('install.apk.pending').then(function (d) {
      if (mine !== apkPreviewGeneration || !d.pending) return;
      renderApkPendingRecovery(prev, d);
    }).catch(function () {});
  }

  // A staged upload survives the browser that made it. After a reload (token gone) or a busy answer,
  // name what the panel is holding and offer to discard it. The button carries the probe's discard
  // reference — not the commit token, which this surface never sees — so the discard is scoped to
  // exactly the entry being shown: if a newer upload has replaced it, the panel refuses and this page
  // re-probes rather than deleting something the operator never saw.
  function renderApkPendingRecovery(prev, d) {
    if (!prev) return;
    prev.innerHTML = '<p class="note">' + esc(t('install.apk.dynamic.pending', 'The panel is holding a previously inspected APK: {package} {version}. Uploading or fetching a new APK will replace it.', { package: d.package, version: d.version })) + '</p>' +
      (locale === 'en' ? '<button class="pbtn" data-token="' + esc(d.discard) + '" onclick="apkDiscard(this)">✕ Discard pending upload</button>' : '<button class="pbtn" data-token="' + esc(d.discard) + '" onclick="apkDiscard(this)">✕ ' + esc(t('install.apk.dynamic.discard_pending', 'Discard pending upload')) + '</button>');
    scheduleInstallColumnAlignment();
  }

  function apkNote(prev, text) { prev.innerHTML = '<p class="note">' + esc(text) + '</p>'; scheduleInstallColumnAlignment(); }

  // After a page load the browser holds no preview token, but the panel may still be holding an
  // inspected upload from before the reload. Probe and surface it rather than letting the operator
  // rediscover it as an error.
  // After a refused discard ([discarding]) the answer replaces the progress line, whatever it is.
  function apkProbePending(discarding) {
    var prev = document.getElementById('apk-preview');
    if (!prev) return;
    var mine = apkPreviewGeneration;
    // On page load, fail quiet: this is an enhancement, and a probe error must not paint a
    // recovery card the panel never confirmed. A real pending entry resurfaces on the next action
    // as upload-busy, which re-probes.
    api('install.apk.pending').then(function (d) {
      if (mine !== apkPreviewGeneration) return;
      if (d.pending) renderApkPendingRecovery(prev, d);
      else if (discarding) apkNote(prev, d.pending === false ? t('install.apk.dynamic.none_pending', 'The panel is no longer holding an APK, so there was nothing to discard.') : t('install.apk.dynamic.discard_failed', 'The panel did not answer, so it may still be holding this APK. Try again in a moment.'));
    }).catch(function () { if (discarding && mine === apkPreviewGeneration) apkNote(prev, t('install.apk.dynamic.discard_failed', 'The panel did not answer, so it may still be holding this APK. Try again in a moment.')); });
  }

  // Upload the chosen APK (raw body), then render its parsed identity + a Confirm-install button.
  window.apkPick = function (input) {
    var f = input.files && input.files[0]; if (!f) return;
    var prev = document.getElementById('apk-preview');
    apkMsg('');
    var mine = ++apkPreviewGeneration;
    apkFetchRequest = null;
    input.value = ''; // so choosing the same file again starts a new upload
    if (prev) { prev.innerHTML = '<p class="note">' + esc(t('install.apk.dynamic.uploading', 'Uploading + inspecting {filename}…', { filename: f.name })) + '</p>'; scheduleInstallColumnAlignment(); }
    api('install.apk', { blob: f }).then(function (d) {
        if (mine !== apkPreviewGeneration) return;
        renderApkPreview(prev, d, UPLOAD_UNCONFIRMED);
      }).catch(function (error) {
        if (mine !== apkPreviewGeneration) return;
        // The panel can refuse the file before it is sent; that answer comes with the error.
        renderApkProblem(prev, replyBody((error && error.reply) || {}).error, UPLOAD_UNCONFIRMED);
      });
  };

  // Have the panel fetch the APK itself. Same review, same token, same commit route as an upload —
  // this only changes where the bytes come from.
  //
  // Cancel tells the PANEL to stop, rather than only abandoning the browser's wait. That distinction
  // matters: a browser-side abort would leave the panel downloading and its staging slot held, so the
  // next attempt would be refused as busy while the page claimed the download had been cancelled.
  function newRequestId() {
    if (window.crypto && crypto.randomUUID) return crypto.randomUUID().replace(/-/g, '');
    return 'r' + Date.now().toString(36) + Math.random().toString(36).slice(2, 10);
  }

  window.apkFetchUrl = function () {
    var input = document.getElementById('apk-url');
    var url = input ? String(input.value || '').trim() : '';
    var prev = document.getElementById('apk-preview');
    if (!url) { apkMsg(t('install.apk.dynamic.paste_url', 'Paste an https:// link to an APK first.')); return; }
    apkMsg('');
    var request = newRequestId();
    var mine = ++apkPreviewGeneration;
    apkFetchRequest = request;
    if (prev) {
      prev.innerHTML = '<p class="note">' + esc(t('install.apk.dynamic.downloading', 'Downloading + inspecting…')) + '</p>' +
        '<button class="pbtn" style="margin-top:8px" onclick="apkCancelFetch()">' + esc(t('install.apk.dynamic.cancel', 'Cancel')) + '</button>';
      scheduleInstallColumnAlignment();
    }
    api('install.apk.from_url', { url: url, request: request }).then(function (d) {
      if (mine !== apkPreviewGeneration) return;
      apkMsg('');
      apkFetchRequest = null;
      if (!d.ok && d.error === 'cancelled') {
        if (prev) { prev.innerHTML = '<p class="note">' + esc(t('install.apk.dynamic.download_cancelled', 'Download cancelled — the panel stopped it.')) + '</p>'; scheduleInstallColumnAlignment(); }
        return;
      }
      renderApkPreview(prev, d, FETCH_UNCONFIRMED);
    }).catch(function () {
      if (mine !== apkPreviewGeneration) return;
      apkMsg('');
      apkFetchRequest = null;
      renderApkProblem(prev, '', FETCH_UNCONFIRMED);
    });
  };

  // Names the request being stopped, so this can never cancel a download the operator has since
  // started in its place.
  window.apkCancelFetch = function () {
    var request = apkFetchRequest;
    if (!request) return;
    var mine = apkPreviewGeneration;
    apkMsg(t('install.apk.dynamic.cancelling', 'Cancelling…'));
    transport.request('install.apk.fetch.cancel', { request: request }).then(function (reply) {
      if (mine !== apkPreviewGeneration) return;
      apkMsg('');
      var d = replyBody(reply);
      if (reply.outcome !== 'applied' || !d.ok || !d.cancelled) return;
      ++apkPreviewGeneration;
      apkFetchRequest = null;
      var prev = document.getElementById('apk-preview');
      if (prev) { prev.innerHTML = '<p class="note">' + esc(t('install.apk.dynamic.download_cancelled', 'Download cancelled — the panel stopped it.')) + '</p>'; scheduleInstallColumnAlignment(); }
    }).catch(function () { if (mine === apkPreviewGeneration) apkMsg(''); });
  };

  // Cancel/Discard is the counterpart of Install: it retires the inspected upload and deletes its
  // staged bytes on the panel. Every discard is scoped — the preview button carries the commit token,
  // the recovery button the probe's discard reference — so it can only remove the exact entry the
  // operator is looking at. It never touches a running install: an entry is claimed only when its
  // install genuinely starts, so a committed APK has left the pending slot for good.
  window.apkDiscard = function (btn) {
    var prev = document.getElementById('apk-preview');
    var token = btn.getAttribute('data-token') || '';
    var mine = ++apkPreviewGeneration;
    btn.disabled = true;
    apkMsg('');
    api('install.apk.discard', { token: token }).then(function (d) {
      if (mine !== apkPreviewGeneration) return;
      if (d.ok) {
        if (prev) {
          prev.innerHTML = '<p class="note">' + esc(d.discarded ? t('install.apk.dynamic.discarded', 'Pending APK discarded.') : t('install.apk.dynamic.none_pending', 'The panel is no longer holding an APK, so there was nothing to discard.')) + '</p>';
          scheduleInstallColumnAlignment();
        }
        return;
      }
      if (d.error !== 'different-pending') {
        btn.disabled = false;
        renderRefusal(document.getElementById('apk-msg'), { rest_api_off: REST_API_OFF }, d.error, ['install.apk.dynamic.discard_failed', 'The panel did not answer, so it may still be holding this APK. Try again in a moment.']);
        scheduleInstallColumnAlignment(); return;
      }
      // Refused: this view is stale — a newer upload owns the slot. Say so, then repaint from the
      // panel's truth instead of leaving a card that lies.
      if (prev) {
        prev.innerHTML = '<p class="note">' + esc(t('install.apk.dynamic.pending_changed', 'The pending upload changed — checking what the panel is holding…')) + '</p>';
        scheduleInstallColumnAlignment();
      }
      apkProbePending(true);
    }).catch(function () {
      btn.disabled = false;
      if (mine !== apkPreviewGeneration) return;
      apkMsg(t('install.apk.dynamic.discard_failed', 'The panel did not answer, so it may still be holding this APK. Try again in a moment.'));
    });
  };

  window.apkInstall = function (btn) {
    btn.disabled = true; apkMsg(t('install.apk.dynamic.installing', 'Installing…'));
    api('install.apk.commit', { token: btn.getAttribute('data-token') || '' }).then(function (d) {
      if (d.status === 'busy') { apkMsg(t('install.apk.dynamic.install_busy', 'The panel is busy with another job, such as an install, uninstall, backup or restore. This APK has not been installed yet. Try again in a minute.')); btn.disabled = false; return; }
      if (d.status === 'stale-or-missing') { apkMsg(t('install.apk.dynamic.stale', 'The panel is no longer holding this APK, so it cannot be installed from here. Choose the file or fetch the link again.')); btn.disabled = false; return; }
      if (d.status !== 'started') {
        renderRefusal(document.getElementById('apk-msg'), APK_REFUSED, d.error || d.status, ['install.apk.dynamic.start_failed', 'The panel did not confirm that this install started. Check on the panel whether the app was installed. If it was not, press Install again.']);
        scheduleInstallColumnAlignment(); btn.disabled = false; return;
      }
      var prev = document.getElementById('apk-preview');
      if (prev) prev.querySelectorAll('button').forEach(function (action) { action.disabled = true; });
      pollApk();
    }).catch(function () { apkMsg(t('install.apk.dynamic.start_failed', 'The panel did not confirm that this install started. Check on the panel whether the app was installed. If it was not, press Install again.')); btn.disabled = false; });
  };

  function pollApk() {
    watchInstall(function (d) { apkMsg(presentation(d.presentation, t('install.apk.dynamic.installing', 'Installing…')).text); }, function (d) {
      var node = document.getElementById('apk-msg');
      if (!node) return;
      if (!d.presentation && /^refused \(/.test(d.message || '')) renderFailure(node, 'install.apk.dynamic.refused', 'The panel refused this APK, so nothing was installed. To update Panel Assistant, use its row on this page or its update in Home Assistant.', d.message);
      else renderPresentedEvidence(node, d.presentation, d.message || 'done');
      scheduleInstallColumnAlignment();
    }, function () { apkMsg(t('install.apk.dynamic.lost_contact', 'This page lost contact with the panel, so it is not known whether the app was installed. Reload this page, then check for the app on the panel before you try again.')); }, 50000);
  }

  function esc(s) { return String(s == null ? '' : s).replace(/[&<>"]/g, function (c) { return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]; }); }

  // --- Uninstall an app ---
  function loadPackages() {
    var sel = document.getElementById('uninst-pkg'); if (!sel) return Promise.resolve();
    return api('packages').then(function (d) {
      var ps = d.packages;
      if (!Array.isArray(ps)) throw new Error('no app list');
      if (!ps.length) { sel.textContent = ''; var none = document.createElement('option'); none.value = ''; none.textContent = t('install.uninstall.dynamic.none', 'no removable apps'); sel.appendChild(none); return true; }
      sel.innerHTML = ps.map(function (p) { return '<option value="' + esc(p.pkg) + '">' + esc(p.label) + ' (' + esc(p.pkg) + ')</option>'; }).join('');
      return true;
    }).catch(function () { sel.textContent = ''; var failed = document.createElement('option'); failed.value = ''; failed.textContent = t('install.uninstall.dynamic.load_failed', 'load failed'); sel.appendChild(failed);
      // Keep the result of an uninstall that has just finished.
      var note = document.getElementById('uninst-msg'); if (note && !note.textContent) note.textContent = t('install.shared.list_failed', 'This page could not get this list from the panel. Reload this page to try again.');
      return false; });
  }
  window.doUninstall = function (btn) {
    var sel = document.getElementById('uninst-pkg'), msg = document.getElementById('uninst-msg');
    var pkg = sel && sel.value; if (!pkg) return;
    if (!confirm(t('install.uninstall.dynamic.confirm', 'Uninstall {package}? This removes the app and its data.', { package: pkg }))) return;
    btn.disabled = true; if (msg) msg.textContent = t('install.uninstall.dynamic.working', 'Uninstalling {package}…', { package: pkg });
    api('uninstall', { pkg: pkg }).then(function (d) {
        if (d.ok) renderPresentedEvidence(msg, { code: 'package-uninstalled', params: { package: pkg } }, 'Uninstalled ' + pkg);
        else if (d.error === 'busy') show(msg, t('install.progress.operation_busy', 'Another operation is running — try again shortly.'));
        else renderRefusal(msg, { rest_api_off: REST_API_OFF, 'no-root': ['install.uninstall.root_unavailable', 'Panel Assistant cannot uninstall apps on this panel. You may be able to remove an app in Android settings on the panel itself.'] }, d.error, ['install.uninstall.dynamic.request_failed', 'The panel did not confirm that the app was removed. Reload this page. If the app is still in the list, try again.'], d.result);
        btn.disabled = false; if (d.ok) loadPackages();
      }).catch(function () { if (msg) msg.textContent = t('install.uninstall.dynamic.request_failed', 'The panel did not confirm that the app was removed. Reload this page. If the app is still in the list, try again.'); btn.disabled = false; });
  };
  var initialPackagesLoad = loadPackages();

  // --- Encrypted backup / restore ---
  var bkMsg = function (t) {
    var e = document.getElementById('bk-msg');
    if (e && e.textContent !== t) { e.textContent = t; scheduleInstallColumnAlignment(); }
  };
  function restoreComponentLabel(name) {
    var labels = { config: ['install.restore.result.component.config', 'Config'], profiles: ['install.restore.result.component.profiles', 'Profiles'], companion: ['install.restore.result.component.companion', 'Companion'], state: ['install.restore.result.component.state', 'Panel state'], wake_words: ['install.restore.result.component.wake_words', 'Wake words'] };
    return labels[name] ? t(labels[name][0], labels[name][1]) : name;
  }
  function renderRestoreResult(body) {
    var node = document.getElementById('bk-msg');
    if (!node) return;
    if (!body || typeof body !== 'object' || Array.isArray(body)) body = {};
    var topFallback = t('install.backup.dynamic.restore_result', 'Restore: {result}', { result: body.message || 'done' });
    node.textContent = '';
    var top = document.createElement('span'); setPresented(top, body.presentation, topFallback); node.appendChild(top);
    var result = body.result;
    if (!result || typeof result !== 'object' || Array.isArray(result)) { scheduleInstallColumnAlignment(); return; }
    ['config', 'profiles', 'companion', 'state', 'wake_words'].forEach(function (name) {
      var item = result[name]; if (!item || typeof item !== 'object' || Array.isArray(item)) return;
      if ((name === 'state' || name === 'wake_words') && item.status === 'succeeded') return;
      node.appendChild(document.createElement('br'));
      var line = document.createElement('span');
      line.appendChild(document.createTextNode(restoreComponentLabel(name) + ': ' + closedToken(RESTORE_OUTCOME, item.status)));
      if (item.items != null) line.appendChild(document.createTextNode(' · ' + String(item.items)));
      if (name !== 'state' && (item.detail || item.presentation)) { // the state detail is only counters
        line.appendChild(document.createTextNode(' · '));
        var detail = document.createElement('span'); setPresented(detail, item.presentation, item.detail || closedToken(RESTORE_OUTCOME, item.status)); line.appendChild(detail);
      }
      node.appendChild(line);
    });
    scheduleInstallColumnAlignment();
  }
  var rsSelection = null, rsPreview = null;
  function invalidateRestorePreview() {
    rsSelection = null; rsPreview = null;
    var prev = document.getElementById('rs-preview');
    if (prev) prev.textContent = '';
    scheduleInstallColumnAlignment();
  }
  var restorePassphrase = document.getElementById('rs-pw');
  if (restorePassphrase) {
    var passphraseChanged = function () {
      if (!rsSelection || restorePassphrase.value === rsSelection.passphrase) return;
      invalidateRestorePreview();
      var picker = document.getElementById('rs-file'); if (picker) picker.value = ''; // so the same file can be chosen again
    };
    restorePassphrase.addEventListener('input', passphraseChanged);
    restorePassphrase.addEventListener('change', passphraseChanged);
  }

  // A backup or settings download that did not arrive. [body] is the panel's refusal; without one it did not answer.
  function renderDownloadFailure(node, body) {
    if (!node) return;
    if (!body) show(node, t('install.backup.dynamic.download_no_answer', 'The file did not reach this page. Check that the panel is switched on and connected, then try again.'));
    else if (body.error === 'busy') show(node, t('install.progress.operation_busy', 'Another operation is running — try again shortly.'));
    else if (body.error === 'rest_api_off') show(node, t(REST_API_OFF[0], REST_API_OFF[1]));
    else if (!presentation(body.presentation, '').fallback) setPresented(node, body.presentation, '');
    else {
      var detail = body.message || body.error;
      renderFailure(node, 'install.backup.dynamic.download_failed', 'No file was downloaded.', detail);
      if (!detail) node.appendChild(document.createTextNode(' ' + t('install.backup.dynamic.request_failed', 'The panel did not give a reason. Try again.')));
    }
    scheduleInstallColumnAlignment();
  }
  function downloadedBlob(reply) {
    if (reply.outcome === 'applied' && reply.result instanceof Blob) return reply.result;
    throw lost(reply) ? new Error('no answer') : { refusal: replyBody(reply) };
  }

  window.doBackup = function (btn) {
    var pw = (document.getElementById('bk-pw') || {}).value || '';
    var plain = !!((document.getElementById('bk-plain') || {}).checked);
    var comp = document.getElementById('bk-comp');
    if (!pw && !plain) {
      bkMsg(t('install.backup.dynamic.passphrase_required', 'Enter a passphrase, or explicitly acknowledge the unencrypted plaintext ZIP.'));
      return;
    }
    btn.disabled = true; bkMsg(pw ? t('install.backup.dynamic.building_encrypted', 'Building encrypted backup…') : t('install.backup.dynamic.building_plain', 'Building unencrypted ZIP…'));
    transport.request('backup', { passphrase: pw, allow_plaintext: plain ? '1' : '0', include_companion: comp && comp.checked ? '1' : '0' })
      .then(downloadedBlob).then(function (b) {
        return downloadName().then(function (panelName) { return { b: b, panelName: panelName }; });
      }).then(function (named) {
        var b = named.b, panelName = named.panelName;
        var a = document.createElement('a'), url = URL.createObjectURL(b);
        // A UTC timestamp keeps a repeat download from sharing a name, so a browser never appends its own
        // suffix after the extension (Safari saved '.hpb-2', which the restore picker refuses).
        var stamp = new Date().toISOString().replace(/[-:.]/g, '');
        a.href = url; a.download = (panelName || 'panel').trim() + '-backup-' + stamp + '.' + (pw ? 'hpb' : 'zip');
        document.body.appendChild(a); a.click(); a.remove(); URL.revokeObjectURL(url);
        bkMsg(pw ? t('install.backup.dynamic.downloaded_encrypted', 'Backup downloaded (encrypted) — keep the passphrase.') : t('install.backup.dynamic.downloaded_plain', 'Backup downloaded (unencrypted ZIP).')); btn.disabled = false;
        return api('install.status').then(function (d) {
          var code = 'backup-ready-state-unavailable', node = document.getElementById('bk-msg');
          if (!node || !d.presentation || d.presentation.code !== code) return;
          var part = document.createElement('span'); setPresented(part, d.presentation, d.message);
          node.appendChild(document.createTextNode(' ')); node.appendChild(part); scheduleInstallColumnAlignment();
        }, function () {});
      }).catch(function (e) {
        renderDownloadFailure(document.getElementById('bk-msg'), e && e.refusal);
        btn.disabled = false;
      });
  };

  window.configExport = function (includeSecrets, btn) {
    var out = document.getElementById('cfg-export-result');
    if (btn) btn.disabled = true;
    if (out) out.textContent = includeSecrets ? t('install.backup.dynamic.export_requesting_secrets', 'Requesting credential-inclusive export…') : t('install.backup.dynamic.export_building', 'Building configuration export…');
    transport.request('config.export', includeSecrets ? { include_secrets: 1 } : {}).then(function (r) {
      // The panel's page loads the export as a file, a page opened directly as the settings themselves.
      if (r.outcome !== 'applied' || r.result instanceof Blob) return downloadedBlob(r);
      if (!r.result || typeof r.result !== 'object' || !Object.keys(r.result).length) throw { refusal: {} };
      return new Blob([JSON.stringify(r.result, null, 2)], { type: 'application/json' });
    }).then(function (blob) {
      return downloadName().then(function (panelName) { return { blob: blob, panelName: panelName }; });
    }).then(function (named) {
      var blob = named.blob, panelName = named.panelName;
      var stem = String(panelName || 'panel').trim().replace(/[^a-zA-Z0-9._-]+/g, '-');
      var link = document.createElement('a'), url = URL.createObjectURL(blob);
      link.href = url; link.download = stem + '-config.json';
      document.body.appendChild(link); link.click(); link.remove(); URL.revokeObjectURL(url);
      if (out) out.textContent = includeSecrets ? t('install.backup.dynamic.export_downloaded_secrets', 'Configuration export downloaded with stored credentials.') : t('install.backup.dynamic.export_downloaded', 'Configuration export downloaded.');
      if (btn) btn.disabled = false;
    }).catch(function (error) {
      renderDownloadFailure(out, error && error.refusal);
      if (btn) btn.disabled = false;
    });
  };

  function renderRestoreRefusal(node, d, general) {
    if (!node) return;
    if (d.status === 'busy') show(node, t('install.progress.operation_busy', 'Another operation is running — try again shortly.'));
    else if (d.presentation) {
      setPresented(node, d.presentation, d.error);
      if (Array.isArray(d.errors)) appendEnglishEvidence(node, d.errors.slice(0, 5).join('; '), ' ');
    }
    else renderRefusal(node, RESTORE_REFUSED, d.error, general);
    scheduleInstallColumnAlignment();
  }

  // Pick a bundle → preview (dry run, non-destructive) → offer a Confirm restore. Passphrase only needed
  // for an encrypted bundle (the server says so if it is one and the field is blank).
  window.restorePick = function (input) {
    invalidateRestorePreview();
    var file = input.files && input.files[0]; if (!file) return;
    var selection = Object.freeze({ file: file, passphrase: (document.getElementById('rs-pw') || {}).value || '' });
    rsSelection = selection;
    var prev = document.getElementById('rs-preview');
    if (prev) { prev.innerHTML = '<p class="note">' + esc(t('install.backup.dynamic.restore_reading', 'Reading preview…')) + '</p>'; scheduleInstallColumnAlignment(); }
    api('restore', { dry_run: 1, passphrase: selection.passphrase, blob: selection.file }).then(function (d) {
        if (rsSelection !== selection || !prev) return;
        if (!d.ok) {
          rsSelection = null; input.value = ''; // so the same file can be chosen again
          prev.innerHTML = '<p class="note"></p>';
          renderRestoreRefusal(prev.firstChild, d, ['install.backup.dynamic.restore_unreadable', 'The panel could not check this backup. Nothing was changed. Choose the file again to retry.']); return;
        }
        var comp = d.companion_files ? window.HaI18n.plural('install.backup.preview_files', d.companion_files, '{package} ({count} file)', '{package} ({count} files)', { package: d.companion_pkg, count: String(d.companion_files) }) : t('install.backup.dynamic.preview_none', 'none');
        prev.innerHTML = '<table class="dt"><tr><th>' + esc(t('install.backup.dynamic.preview_panel', 'Panel')) + '</th><td>' + esc(d.panel_id) + '</td></tr>' +
          '<tr><th>' + esc(t('install.backup.dynamic.preview_config_keys', 'Config keys')) + '</th><td>' + esc(d.config_keys) + '</td></tr>' +
          '<tr><th>' + esc(t('install.backup.dynamic.preview_companion', 'Home Assistant Companion login')) + '</th><td>' + esc(comp) + '</td></tr></table>' +
          // Only when the bundle marked itself incomplete. A healthy backup says nothing here, so the
          // warning cannot become background furniture the owner stops reading.
          (d.state_unavailable ? '<p class="note">⚠ ' + esc(t('install.backup.dynamic.preview_state_unavailable', 'This backup is missing some data, because the panel that made it could not read it at the time. The settings can still be restored, but not what the panel had learned, such as sleep times. If you have another backup of this panel, use that one instead.')) + '</p>' : '') +
          (d.config_warnings || []).map(function (warning) { return '<p class="note">⚠ ' + esc(warning) + '</p>'; }).join('') +
          '<button class="pbtn" style="margin-top:8px" onclick="restoreConfirm(this)">⚠ ' + esc(t('install.backup.dynamic.restore_now', 'Restore this bundle now')) + '</button>';
        rsPreview = selection;
        scheduleInstallColumnAlignment();
      }).catch(function () {
        if (rsSelection !== selection) return;
        rsSelection = null; input.value = '';
        if (prev) prev.innerHTML = '<p class="note">' + esc(t('install.backup.dynamic.preview_failed', 'This file could not be checked with the panel. Nothing was changed. Check that the panel is switched on and connected, then choose the file again.')) + '</p>';
        scheduleInstallColumnAlignment();
      });
  };

  window.restoreConfirm = function (btn) {
    var selection = rsPreview;
    if (!selection || selection !== rsSelection || !btn || btn.parentNode !== document.getElementById('rs-preview')) return;
    var input = document.getElementById('rs-file');
    var pw = (document.getElementById('rs-pw') || {}).value || '';
    if (!input || input.files[0] !== selection.file || pw !== selection.passphrase) { invalidateRestorePreview(); return; }
    if (!confirm(t('install.backup.dynamic.restore_confirm', 'Restore overwrites this panel\'s config and, if included in the backup, Home Assistant Companion data. Continue?'))) return;
    btn.disabled = true; bkMsg(t('install.backup.dynamic.restoring', 'Restoring…'));
    api('restore', { passphrase: selection.passphrase, blob: selection.file }).then(function (d) {
        if (d.status !== 'started') { renderRestoreRefusal(document.getElementById('bk-msg'), d, ['install.backup.dynamic.restore_start_failed', 'This page could not confirm that the restore started, so it may be running. Wait a few minutes, then reload this page and check your settings before you restore again.']); btn.disabled = false; return; }
        pollRestore();
      }).catch(function () { bkMsg(t('install.backup.dynamic.restore_start_failed', 'This page could not confirm that the restore started, so it may be running. Wait a few minutes, then reload this page and check your settings before you restore again.')); btn.disabled = false; });
  };

  function pollRestore() {
    watchInstall(function () { bkMsg(t('install.backup.dynamic.restoring', 'Restoring…')); }, renderRestoreResult,
      function () { bkMsg(t('install.progress.lost_contact_reload', 'This page stopped getting progress from the panel, so the result is not known. The panel may have finished or may still be working. Reload this page and check before you try again.')); }, 60000);
  }

  // Config-only bundles are intentionally separate from full device backups. Preview first and carry
  // the config fingerprint into apply so another writer cannot invalidate the reviewed changes.
  window.configImport = function (input) {
    var file = input.files && input.files[0]; if (!file) return;
    var out = document.getElementById('cfg-import-result'), sent = false;
    file.text().then(function (bodyText) {
      return transport.request('config.import', { dry_run: 1, body: bodyText })
        .then(function (r) { if (r.outcome !== 'applied') throw { reply: r }; return replyBody(r); })
        .then(function (dry) {
          var changes = dry.changes || [];
          var summary = changes.length ? changes.map(function (c) {
            return '  ' + c.key + ': ' + (c.from == null ? '(unset)' : c.from) + ' → ' + c.to;
          }).join('\n') : '  (no changes)';
          var changedLead = window.HaI18n.plural('install.import.changed', changes.length, 'Import will change {count} setting:', 'Import will change {count} settings:', { count: String(changes.length) });
          if (!confirm(changedLead + '\n\n' + summary + '\n\n' + t('install.import.apply_question', 'Apply now?'))) {
            if (out) out.textContent = t('install.backup.dynamic.import_cancelled', 'Import cancelled.');
            return;
          }
          sent = true;
          return transport.request('config.import', { expected_cfg: dry.expected_cfg || '', body: bodyText })
            .then(function (r) {
              if (r.outcome !== 'applied') throw { reply: r };
              // Leave the list of settings that were not applied on screen.
              var res = replyBody(r), partial = res.status === 'partial';
              if (out) {
                out.textContent = '';
                var controlled = document.createElement('span');
                controlled.textContent = t('install.backup.dynamic.import_summary', 'Import {status} · applied {applied}, skipped {skipped}', { status: closedToken(CONFIG_IMPORT_STATUS, res.status), applied: String((res.applied || []).length), skipped: String((res.skipped || []).length) });
                out.appendChild(controlled);
                var evidenceParts = [];
                if ((res.pending || []).length) evidenceParts.push('pending:\n  ' + res.pending.join('\n  '));
                if ((res.warnings || []).length) evidenceParts.push('warnings:\n  ' + res.warnings.join('\n  '));
                if ((res.errors || []).length) evidenceParts.push('errors:\n  ' + res.errors.join('\n  '));
                if (evidenceParts.length) { out.appendChild(document.createTextNode('\n')); var evidence = document.createElement('span'); evidence.className = 'install-raw-evidence'; evidence.setAttribute('lang', 'en'); evidence.textContent = evidenceParts.join('\n'); out.appendChild(evidence); }
                out.appendChild(document.createTextNode('\n' + (partial
                  ? t('install.backup.dynamic.import_partial_next', 'Some settings were not applied or are still waiting; see the details above. Check your settings in Configure.')
                  : t('install.backup.dynamic.import_reloading', 'Reloading to show the imported settings…'))));
              }
              if (!partial) setTimeout(function () { location.reload(); }, 1800);
            });
        });
    }).catch(function (e) {
      var d = replyBody((e && e.reply) || {});
      if (d.error === 'rest_api_off') { show(out, t(REST_API_OFF[0], REST_API_OFF[1])); return; }
      renderRefusal(out, IMPORT_REFUSED, d.status, sent
        ? ['install.backup.dynamic.import_unconfirmed', 'This page could not confirm the import, so some settings may have changed. Reload this page and check them before you import again.']
        : ['install.backup.dynamic.preview_failed', 'This file could not be checked with the panel. Nothing was changed. Check that the panel is switched on and connected, then choose the file again.'],
        (d.errors || []).map(function (line) { return '\n' + line; }).join('') || d.message);
    });
    input.value = '';
  };

  // Show progress and results beside the server-rendered vendor taming and display forms.
  if (document.addEventListener) document.addEventListener('submit', function (event) {
    var form = event.target;
    if (!form || form.tagName !== 'FORM') return;
    // Compare resolved URLs, not pathnames: behind Panel Assistant's proxy the base is not the origin root.
    var path, tame = 'tame', density = 'display.density';
    try {
      path = new URL(form.getAttribute('action'), document.baseURI).pathname;
      path = /\/tame$/.test(path) ? tame : /\/display\/density$/.test(path) ? density : null;
    } catch (_) { return; }
    if (!path) return;
    event.preventDefault();
    var submitter = event.submitter;
    var fields = {};
    new FormData(form).forEach(function (value, key) { fields[key] = value; });
    if (submitter && submitter.name) fields[submitter.name] = submitter.value;
    var note = form.querySelector('.protected-form-result');
    if (!note) {
      note = document.createElement('p'); note.className = 'note protected-form-result'; form.appendChild(note);
    }
    note.textContent = t('install.backup.dynamic.form_applying', 'Applying…');
    if (submitter) submitter.disabled = true;
    transport.request(path, fields).then(function (response) {
      var result = replyBody(response);
      if (response.outcome !== 'applied' || result.ok !== true) {
        throw lost(response) ? new Error('') : { answer: result, message: result.message || result.error || response.code || response.outcome };
      }
      return result;
    }).then(function (result) {
      var applied = presentation(result.presentation, result.message || t('install.backup.dynamic.form_applied', 'Applied.'));
      note.textContent = applied.text + ' ' + t('install.backup.dynamic.form_returning', 'Returning to this card…');
      var target = installCardHref(path === tame ? '#cfg-tame' : '#cfg-display');
      setTimeout(function () { location.href = target; }, path === tame ? 1800 : 900);
    }).catch(function (error) {
      var answer = error && error.answer, detail = error && error.message;
      if (answer && answer.error === 'rest_api_off') show(note, t(REST_API_OFF[0], REST_API_OFF[1]));
      else if (answer && typeof answer.reason === 'string') show(note, answer.reason); // already in the page's language
      else if (answer) renderFailure(note, 'install.backup.dynamic.form_failed', 'The panel could not complete this change. Reload this page to see the current state.', detail);
      else renderFailure(note, 'install.backup.dynamic.form_unconfirmed', 'The panel did not answer, so this change may or may not have been made. Reload this page to check before you try again.', detail);
      if (submitter && submitter.id === 'tame-package-submit' && typeof updateTamePackageSubmit === 'function') {
        updateTamePackageSubmit();
      } else if (submitter) submitter.disabled = false;
    });
  });

  // Server-rendered Install cards support the same scroll-and-flash deep links as Configure fields.
  if (typeof location !== 'undefined' && location.hash) {
    var target = document.getElementById(location.hash.slice(1));
    if (target) setTimeout(function () {
      target.scrollIntoView({ behavior: 'smooth', block: 'center' });
      target.classList.add('flash');
      setTimeout(function () { target.classList.remove('flash'); }, 1800);
    }, 0);
  }

  var alignInstallColumns = window.CardColumnAlignment
    ? window.CardColumnAlignment.attach('install-cards')
    : function () {};
  scheduleInstallColumnAlignment = function () {
    alignInstallColumns();
    if (installCardMemoryReady && window.CardSizeMemory) window.CardSizeMemory.settle('install-cards', 1200);
  };
  scheduleInstallColumnAlignment();

  // Recover visibility of a staged upload abandoned before this page load — back/refresh loses the
  // preview token but not the panel-side file. (Issue #96)
  apkProbePending();

  // The last Request join on a stock 4.x gateway: when it was sent and what the gateway logged about it.
  function showRadioJoin(join) {
    var row = document.getElementById('radio-join-row'), cell = document.getElementById('radio-join');
    if (!row || !cell) return;
    if (!join || typeof join.outcome !== 'string') { row.style.display = 'none'; return; }
    var at = Number(join.requested_at_ms), parts = [];
    if (isFinite(at) && at > 0) parts.push(new Date(at).toLocaleTimeString(locale));
    var outcome = closedToken(RADIO_JOIN, join.outcome);
    if (join.outcome === 'searching' && typeof join.countdown === 'number') outcome += ' (' + join.countdown + ' s)';
    if (join.outcome === 'joined' && typeof join.network === 'string') outcome += ' (' + join.network + ')';
    parts.push(outcome);
    // What the radio itself did during the search, from the gateway's own output.
    // Its advice to start again is wrong after a join that worked, and a repeat after not_received.
    var radioSays = join.outcome !== 'joined' && join.outcome !== 'cancelled' && !(join.outcome === 'not_received' && join.radio === 'not_captured');
    if (radioSays && typeof join.radio === 'string' && Object.prototype.hasOwnProperty.call(RADIO_JOIN_RADIO, join.radio)) {
      parts.push(closedToken(RADIO_JOIN_RADIO, join.radio));
    }
    cell.textContent = parts.join(' · ');
    row.style.display = '';
    // The gateway's answer arrives within seconds to minutes: follow it while the wait is still open.
    if (join.outcome === 'waiting' || join.outcome === 'searching') followRadioJoin();
  }

  // One read every 5 s; a read that fails or answers without the radio is tried again, so the row never
  // stays on a stale open outcome. Only a panel that says it has no radio ends the follow.
  function followRadioJoin() {
    setTimeout(function () {
      api('radio').then(function (d) {
        if (d && d.present) showRadioJoin(d.last_join);
        else if (!d || d.present !== false) followRadioJoin();
      }).catch(followRadioJoin);
    }, 5000);
  }

  // Radio card: show it only when this panel actually has an EFR32 radio gateway.
  var initialRadioLoad = api('radio').then(function (d) {
    if (!d || !d.present) return true;
    var card = document.getElementById('radiocard'), st = document.getElementById('radio-status'),
        health = document.getElementById('radio-health');
    if (st) setPresented(st, d.presentations && d.presentations.status, d.status || '');
    if (health) health.textContent = closedToken(RADIO_STATE, d.state || 'unknown');
    showRadioJoin(d.last_join);
    if (card) { card.style.display = ''; scheduleInstallColumnAlignment(); }
    return true;
  }).catch(function () { return false; });

  // Hydrate every picker component's version list on load.
  var initialVersionLoads = [];
  document.querySelectorAll('.comprow[data-name]').forEach(function (r) {
    initialVersionLoads.push(loadVersions(r.getAttribute('data-name')));
  });
  Promise.all([initialPackagesLoad, initialRadioLoad].concat(initialVersionLoads)).then(function (outcomes) {
    if (!outcomes.every(function (ok) { return ok !== false; })) return;
    installInitialLoadsComplete = true;
    installCardMemoryReady = true;
    scheduleInstallColumnAlignment();
  });
})();
