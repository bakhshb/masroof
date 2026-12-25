package com.baraa.masroof.application.update

class UpdateChecker(
    private val installedVersionCode: Int,
) {
    fun isUpdateAvailable(manifest: UpdateManifest): Boolean =
        manifest.versionCode > installedVersionCode

    fun evaluate(manifest: UpdateManifest): UpdateCheckResult =
        if (isUpdateAvailable(manifest)) {
            UpdateCheckResult.UpdateAvailable(manifest)
        } else {
            UpdateCheckResult.UpToDate
        }
}

sealed interface UpdateCheckResult {
    data object UpToDate : UpdateCheckResult

    data class UpdateAvailable(val manifest: UpdateManifest) : UpdateCheckResult
}
