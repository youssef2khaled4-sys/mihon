package eu.kanade.tachiyomi.ui.reader.viewer

import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage

/**
 * Holds a page back until its translation lands, when the sheet asks for that: the picture stays
 * blurred, or dimmed where the platform cannot blur, and clears the moment the page has a translated
 * image, because the translated page reloads its holder and this runs again.
 */
fun ReaderPageImageView.gateUntilTranslated(activity: ReaderActivity, page: ReaderPage) {
    val look = activity.viewModel.look
    val waiting = !look.showBeforeTranslation &&
        activity.viewModel.translationOn &&
        page.translatedStream == null
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        setRenderEffect(
            if (waiting) RenderEffect.createBlurEffect(30f, 30f, Shader.TileMode.CLAMP) else null,
        )
    }
    alpha = if (waiting) 0.4f else 1f
}
