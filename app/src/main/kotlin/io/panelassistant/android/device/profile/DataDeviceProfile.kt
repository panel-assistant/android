package io.panelassistant.android.device.profile

import io.panelassistant.android.device.BacklightRoute
import io.panelassistant.android.config.Validation
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.EvdevButton
import io.panelassistant.android.device.LedMechanism
import io.panelassistant.android.device.LocalWake
import io.panelassistant.android.device.PackageDesiredState
import io.panelassistant.android.device.PackageIntent
import io.panelassistant.android.device.ProvisioningImportance
import io.panelassistant.android.device.ProvisioningIntent
import io.panelassistant.android.device.RelayPolarity
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.VendorService
import io.panelassistant.android.platform.EzspSerialMode
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.device.WebViewPolicy
import io.panelassistant.android.hardware.LedTransfer
import io.panelassistant.android.hardware.TransferCurve

/** DeviceProfile adapter for a validated declarative document. */
class DataDeviceProfile internal constructor(
    val document: ProfileDocument,
    private val productVersion: String,
    override val revision: String,
    private val trustedBundledContent: Boolean,
) : DeviceProfile {
    override val id = document.id
    override val displayName = document.displayName
    override val socClass = document.socClass
    override val knownLogNoise = document.logging.knownNoise.toSet()
    override val settingDefaults = document.settingDefaults.mapValues { (key, value) ->
        (ProfileValidator.settingDefault(key, value) as? Validation.Ok)?.normalized
            ?: error("Invalid setting default '$key' in an unvalidated profile.")
    }
    override val soc = document.soc
    override val profileLinks = buildList {
        document.metadata.source?.let { add(ProfileLink("Panel details", it)) }
        addAll(document.metadata.links)
    }.distinctBy { it.url }
    override val suForm = SuForm.ofYaml(document.platform.suForm) ?: SuForm.NONE
    override val appCanSu = document.platform.appCanSu
    override val hasRecents = document.platform.hasRecents
    override val declarationsFromCatalog = true
    override val hasNativeNavbar = document.platform.hasNativeNavbar
    override val hasPhysicalButtons = document.input.hasPhysicalButtons
    override val vendorHomePackages = document.platform.launcher.vendorHomePackages.toSet()
    override val vendorService = document.platform.launcher.vendorService?.let { VendorService.of(it.activity, it.port) }
    // Never default an unknown name to NONE: a NONE LED is stated unsupported and Panel Assistant deletes
    // the entity. The validator refuses the profile first (`unknown-led-mechanism`), so this is unreachable.
    override val ledMechanism = LedMechanism.ofYaml(document.hardware.led.mechanism)
        ?: error("Unknown LED mechanism '${document.hardware.led.mechanism}' in an unvalidated profile.")
    override val ledTransfer: LedTransfer =
        if (document.hardware.led.transfer == LedTransfer.RK3576_FOUR_BIT) {
            LedTransfer.Rk3576FourBit
        } else {
            LedTransfer.curved(validCurve(document.hardware.led.curve))
        }
    override val ledCount = document.hardware.led.count
    override val backlightTransfer: TransferCurve = validCurve(document.hardware.backlight?.curve)
    override val backlightRoute: BacklightRoute =
        if (document.hardware.backlight?.route == "setting") BacklightRoute.SETTING else BacklightRoute.NODE
    override val minBrightness = document.hardware.minBrightness
    override val buttonBacklightTransfer: TransferCurve = validCurve(document.hardware.buttonBacklight)
    override val screenOff = ScreenOff.ofYaml(document.hardware.screenOff) ?: ScreenOff.BRIGHTNESS_ZERO
    override val hasButtonBacklight = document.hardware.hasButtonBacklight
    override val localWake = document.hardware.localWake?.mapNotNullTo(mutableSetOf()) { LocalWake.ofYaml(it) }
    override val cameraDeclared = document.hardware.cameraDeclared
    override val microphoneDeclared = document.hardware.microphoneDeclared
    override val microphoneCapture = document.hardware.microphoneCapture
    override val hasSpeaker = document.hardware.hasSpeaker
    override val batteryDeclared = document.hardware.batteryDeclared
    override val cameraLensOffsetPx = document.hardware.cameraLensOffsetPx
    override val touchClickGain = document.hardware.touchClickGain ?: 0.2f
    override val zigbeeGatewayDir = document.hardware.zigbeeGatewayDir
    override val ezspMode = document.hardware.ezspMode?.let {
        EzspSerialMode.ofYaml(it) ?: error("Unknown EZSP serial mode '$it' in an unvalidated profile.")
    }
    override val relayBase = document.hardware.relayBase
    override val relayBaseFallbacks = document.hardware.relayBaseFallbacks
    override val relayCount = document.hardware.relayCount
    override val relayPolarity = document.hardware.relayPolarity?.let {
        RelayPolarity.ofYaml(it) ?: error("Unknown relay polarity '$it' in an unvalidated profile.")
    } ?: RelayPolarity.NORMAL
    override val relayGpioControl = document.hardware.relayGpioControl
    override val outputGpioControl = document.hardware.outputGpioControl
    override val buttonLedGpioBase = document.hardware.buttonLedGpioBase
    override val proximityDeclared = document.sensors.proximityDeclared
    override val proximityTech = document.sensors.proximityTechnology
    override val proximityCalibration = document.sensors.proximityCalibration
    override val proximityGpio = document.sensors.proximityGpio
    override val proximityKeys = document.input.proximityKeys
    override val lightTech = document.sensors.lightTechnology
    override val hasCht8305 = document.sensors.cht8305
    override val hasCht8305AndroidFallback = document.sensors.cht8305AndroidFallback
    override val hasVi530x = document.sensors.vi530x
    override val hasExCtlHuman = document.sensors.exCtlHuman
    override val roomTempOffsetC = document.sensors.roomTempOffsetC
    override val manufacturer = document.identity.manufacturer
    override val model = document.identity.model
    override val evdevButtons = document.input.evdevButtons.map {
        EvdevButton(it.node, it.code, it.grab, it.eventType, it.sw, it.release, it.deviceName)
    }
    override val cpuGovernors = document.cpu.governors
    override fun displayGeometry(physicalWidthPx: Int, physicalHeightPx: Int) =
        DisplayGeometryResolver.resolve(document.display, productVersion, physicalWidthPx, physicalHeightPx)
    override val provisioning = ProvisioningIntent(
        webViewArtifactId = document.provisioning.software.webView?.artifact,
        webViewPolicy = document.provisioning.software.webView?.let {
            WebViewPolicy(
                abis = it.abis.toSet(),
                providers = it.providers.toSet(),
                maxMajor = it.maxMajor,
            )
        } ?: WebViewPolicy.EMPTY,
        companionMaxVersion = document.provisioning.software.companion?.maxVersion,
        density = when (val density = document.provisioning.display.density) {
            is ProfileDensity.Fixed -> density.value
            is ProfileDensity.Strategy -> when (density.id) {
                "nspanel-variant" -> if ("120" in productVersion.substringBefore('_')) 250 else 160
                else -> null
            }
            null -> null
        },
        fontScale = document.provisioning.display.fontScale,
        packages = document.provisioning.packages.map {
            PackageIntent(
                packageName = it.packageName,
                desiredState = when (it.desiredState) {
                    ProfilePackageDesiredState.DISABLED -> PackageDesiredState.DISABLED
                },
                importance = when (it.importance) {
                    // Imported authors may recommend packages in the preview, but that declaration must
                    // not feed the privileged "Tame all recommended" action.
                    ProfileProvisioningImportance.RECOMMENDED -> if (trustedBundledContent) {
                        ProvisioningImportance.RECOMMENDED
                    } else {
                        ProvisioningImportance.OPTIONAL
                    }
                    ProfileProvisioningImportance.OPTIONAL -> ProvisioningImportance.OPTIONAL
                },
                tags = it.tags,
                note = it.note,
            )
        },
        recipeIds = document.provisioning.recipes.mapTo(linkedSetOf()) { it.id },
    )

    override fun panelModelLabel(productVersion: String): String =
        if (document.identity.modelLabelStrategy == "nspanel-product-version") {
            when {
                productVersion.startsWith(S6_VERSION_PREFIX, ignoreCase = true) ->
                    "NSPanel 86P" + nspanelFirmwareVersion(productVersion)?.let { " · fw $it" }.orEmpty()
                productVersion.startsWith("NSPanel", ignoreCase = true) -> {
                    val suffix = productVersion.substringBefore('_').drop("NSPanel".length)
                    if (suffix.isBlank()) displayName
                    else "NSPanel $suffix" + nspanelFirmwareVersion(productVersion)?.let { " · fw $it" }.orEmpty()
                }
                else -> displayName
            }
        } else {
            displayName
        }

    private fun nspanelFirmwareVersion(value: String): String? = when {
        value.startsWith(S6_VERSION_PREFIX, ignoreCase = true) -> value.drop(S6_VERSION_PREFIX.length)
        value.startsWith("NSPanel", ignoreCase = true) -> value.substringAfter('_', "")
        else -> ""
    }.ifBlank { null }

    private companion object {
        const val S6_VERSION_PREFIX = "s6_android_"
    }
}

internal fun ProfileDocument.matchedRule(rawFacts: DeviceFacts): ProfileMatchedRule? {
    if (match.fallback) return null
    val facts = rawFacts.normalized()
    return match.any.asSequence()
        .mapNotNull { it.matchRule(facts) }
        .maxByOrNull { it.priority }
}

private fun ProfileMatchGroup.matchRule(facts: DeviceFacts): ProfileMatchedRule? {
    val predicates = all.map { predicate ->
        val actual = when (predicate.field) {
            ProfileFact.MODEL -> facts.model
            ProfileFact.DEVICE -> facts.device
            ProfileFact.PRODUCT_VERSION -> facts.productVersion
            ProfileFact.BUILD_DISPLAY -> facts.buildDisplay
            ProfileFact.LINEAGE_DEVICE -> facts.lineageDevice
            ProfileFact.SYSTEM_DEVICE -> facts.systemDevice
            ProfileFact.SMATEK_SHOW_NAVIGATIONBAR -> facts.smatekShowNavigationBar
            ProfileFact.OEM_PRODUCT_BRAND -> facts.oemProductBrand
            ProfileFact.PX30_EVB_VARIANT -> facts.px30EvbVariant
            ProfileFact.OEM_PRODUCT_NAME -> facts.oemProductName
            ProfileFact.BUILD_TYPE -> facts.buildType
            ProfileFact.HARDWARE -> facts.hardware
            ProfileFact.BOARD -> facts.board
            ProfileFact.PRODUCT -> facts.product
        }
        val value = when (predicate.op) {
            ProfileMatchOp.NOT_EQUALS -> {
                if (predicate.values.any { expected -> actual == expected }) return null
                predicate.values.firstOrNull() ?: return null
            }
            ProfileMatchOp.EQUALS -> predicate.values.firstOrNull { expected -> actual == expected } ?: return null
            ProfileMatchOp.STARTS_WITH -> predicate.values.firstOrNull { expected -> actual.startsWith(expected) } ?: return null
            ProfileMatchOp.CONTAINS -> predicate.values.firstOrNull { expected -> expected in actual } ?: return null
        }
        ProfileMatchedPredicate(predicate.field, predicate.op, value, actual)
    }
    return ProfileMatchedRule(priority, predicates)
}

internal fun ProfileDocument.matchedGroupPriority(rawFacts: DeviceFacts): Int? = matchedRule(rawFacts)?.priority

internal fun ProfileDocument.matches(rawFacts: DeviceFacts): Boolean = matchedGroupPriority(rawFacts) != null

/** The validator refuses an invalid curve before a profile is activated; this only keeps the fallback explicit. */
private fun validCurve(curve: ProfileLightCurve?): TransferCurve =
    curve?.let { runCatching { it.toTransferCurve() }.getOrNull() } ?: TransferCurve.Identity
