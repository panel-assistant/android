package io.panelassistant.android.assist

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject

/** [SoundLink.Page] as a WebView nobody sees, running `sound-link.js` for as long as one conversation. */
@SuppressLint("RequiresFeature") // [supported] is asked before a conversation starts.
internal class SoundLinkPage(private val context: Context, private val heard: (ShortArray) -> Unit) : SoundLink.Page {
    override val messages = Channel<JSONObject>(Channel.UNLIMITED)
    private val main = Handler(Looper.getMainLooper())

    // The page speaks first: the app is given its way back only with a message.
    private var page: JavaScriptReplyProxy? = null
    private var view: WebView? = null
    private var closed = false

    init {
        main.post { if (!closed) runCatching(::load).onFailure { messages.close(it) } }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun load() {
        val made = WebView(context).also { view = it }
        made.settings.javaScriptEnabled = true
        made.settings.mediaPlaybackRequiresUserGesture = false
        made.webViewClient = object : WebViewClient() {
            // The dashboard recovers its own page; unanswered here, Android would end the whole app.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                close()
                return true
            }
        }
        WebViewCompat.addWebMessageListener(made, "panelSoundLink", setOf(ORIGIN)) { _: WebView, message: WebMessageCompat, _: Uri, _: Boolean, reply: JavaScriptReplyProxy ->
            page = reply
            if (message.type == WebMessageCompat.TYPE_ARRAY_BUFFER) {
                val bytes = message.arrayBuffer
                heard(ShortArray(bytes.size / 2).also { ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) })
            } else messages.trySend(JSONObject(message.data.orEmpty()))
        }
        val script = context.assets.open("sound-link.js").bufferedReader().use { it.readText() }
        // A secure origin, which the browser asks for before it processes sound; the name resolves nowhere.
        made.loadDataWithBaseURL("$ORIGIN/", "<!doctype html><script>$script</script>", "text/html", "utf-8", null)
    }

    override fun tell(message: JSONObject) {
        main.post { page?.postMessage(message.toString()) }
    }

    override fun sound(samples: ShortArray) {
        val bytes = ByteArray(samples.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(samples)
        main.post { page?.postMessage(bytes) }
    }

    override fun close() {
        messages.close()
        main.post {
            closed = true
            page = null
            view?.destroy()
            view = null
        }
    }

    companion object {
        private const val ORIGIN = "https://sound-link.invalid"

        /** What the WebView must offer for this page. */
        val NEEDS = listOf(WebViewFeature.WEB_MESSAGE_LISTENER, WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)
    }
}
