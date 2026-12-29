package ru.onepe.voice

import android.os.Build
import org.json.JSONObject

data class DeviceIdentity(
    val installId: String,
    val manufacturer: String,
    val model: String,
    val device: String,
    val product: String,
    val sdk: Int,
    val appVersion: String,
) {
    fun toHelloJson(): JSONObject = JSONObject()
        .put("type", "hello")
        .put("clientVersion", 2)
        .put("supportsOpus", true)
        .put("installId", installId)
        .put("manufacturer", manufacturer)
        .put("model", model)
        .put("device", device)
        .put("product", product)
        .put("sdk", sdk)
        .put("appVersion", appVersion)

    fun displaySummary(): String {
        val cleanModel = if (model.startsWith(manufacturer, ignoreCase = true)) {
            model
        } else {
            "$manufacturer $model"
        }
        return "$cleanModel (Android ${Build.VERSION.RELEASE})"
    }

    companion object {
        fun collect(prefs: VoicePrefs): DeviceIdentity = DeviceIdentity(
            installId = prefs.installId,
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            device = Build.DEVICE.orEmpty(),
            product = Build.PRODUCT.orEmpty(),
            sdk = Build.VERSION.SDK_INT,
            appVersion = BuildConfig.VERSION_NAME,
        )
    }
}
