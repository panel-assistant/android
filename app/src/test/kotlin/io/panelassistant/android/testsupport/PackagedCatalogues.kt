package io.panelassistant.android.testsupport

import io.panelassistant.android.i18n.CatalogueLoader
import java.io.File

/** A catalogue as the APK carries it (`i18n/de.json`): the file the build wrote before this test run. */
internal fun packagedCatalogue(path: String): String = File(System.getProperty("hapaneld.test.catalogues"), path).readText()

/** The app's texts, read as the app reads them. */
internal fun packagedCatalogues(): CatalogueLoader = CatalogueLoader(::packagedCatalogue)
