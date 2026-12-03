package moe.desupon.feature.settings

enum class AppUpdateStatus {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    AVAILABLE,
    DOWNLOADING,
    FAILED,
}

data class AppUpdateUiState(
    val currentVersion: String,
    val status: AppUpdateStatus = AppUpdateStatus.IDLE,
    val availableVersion: String? = null,
)
