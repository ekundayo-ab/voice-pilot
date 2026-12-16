package app.voicepilot;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import java.util.function.Consumer;
import org.json.JSONObject;

/**
 * The drawing layer: a transparent WebView that renders Claude's SVG (fills, gradients, circles, layers)
 * and animates it being drawn (assets/canvas.html). It reports the pen position so the cursor can follow.
 */
@SuppressLint({"SetJavaScriptEnabled", "ViewConstructor"})
class SvgCanvas extends WebView {
    interface Pen { void at(float x, float y); }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Pen pen;
    private Consumer<String> onDone;
    private boolean ready;
    private Runnable pending;

    SvgCanvas(Context ctx, Pen pen) {
        super(ctx);
        this.pen = pen;
        setBackgroundColor(Color.TRANSPARENT);
        getSettings().setJavaScriptEnabled(true);
        getSettings().setBlockNetworkLoads(true); // drawings never fetch anything
        getSettings().setAllowFileAccess(false);
        addJavascriptInterface(new Bridge(), "Pilot");
        setWebViewClient(new android.webkit.WebViewClient() {
            @Override public void onPageFinished(WebView v, String url) {
                ready = true;
                if (pending != null) { pending.run(); pending = null; }
            }
        });
        loadUrl("file:///android_asset/canvas.html");
    }

    /** The SVG so far, while Claude is still writing it. viewW/viewH: the screenshot size its coordinates are in. */
    void stream(String partialSvg, int viewW, int viewH) { call("stream", partialSvg, viewW, viewH); }

    /** The complete SVG. onDone gets "Drawn." once every shape is traced, or an error. */
    void draw(String svg, int viewW, int viewH, Consumer<String> onDone) {
        this.onDone = onDone;
        call("finish", svg, viewW, viewH);
    }

    private void call(String fn, String svg, int viewW, int viewH) {
        Runnable run = () -> evaluateJavascript(fn + "(" + JSONObject.quote(svg) + "," + viewW + "," + viewH + ")", null);
        if (ready) run.run(); else pending = run; // only the latest matters before the page loads
    }

    void clear() { if (ready) evaluateJavascript("clearAll()", null); }

    private class Bridge {
        @JavascriptInterface public void cursor(float x, float y) { main.post(() -> pen.at(x, y)); }
        @JavascriptInterface public void done(String result) {
            main.post(() -> { Consumer<String> d = onDone; onDone = null; if (d != null) d.accept(result); });
        }
    }
}
