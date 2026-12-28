package ec.uio.marketintelligence;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.webkit.WebView;
import androidx.activity.result.ActivityResult;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.WebViewListener;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.IOException;
import java.util.Arrays;

@CapacitorPlugin(name = "UIOReport")
public final class UIOReport extends Plugin {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable timeout = this::clear;
    private ReportBuffer buffer;
    private PluginCall picker;
    private byte[] document;

    @Override public void load() {
        bridge.addWebViewListener(new WebViewListener() {
            @Override public void onPageStarted(WebView view) { clear(); }
        });
    }

    private boolean trusted() {
        String page = bridge.getWebView().getUrl();
        if (page == null || getActivity().isFinishing() || getActivity().isDestroyed()) return false;
        Uri url = Uri.parse(page);
        return "https".equals(url.getScheme()) && "localhost".equals(url.getEncodedAuthority());
    }

    @PluginMethod public void begin(PluginCall call) {
        main.post(() -> {
            if (!trusted() || picker != null || buffer != null) {
                call.reject("Unavailable");
                return;
            }
            try {
                buffer = new ReportBuffer(call.getInt("size", 0));
                main.postDelayed(timeout, 120_000);
                call.resolve();
            } catch (IllegalArgumentException e) { call.reject("Invalid size"); }
        });
    }

    @PluginMethod public void append(PluginCall call) {
        main.post(() -> {
            String data = call.getString("data", "");
            if (!trusted() || buffer == null || picker != null || data.length() > 65536) {
                call.reject("Unavailable");
                return;
            }
            try {
                byte[] bytes = Base64.decode(data, Base64.NO_WRAP);
                try { buffer.append(call.getInt("offset", -1), bytes); }
                finally { Arrays.fill(bytes, (byte) 0); }
                call.resolve();
            } catch (IllegalArgumentException e) {
                clear();
                call.reject("Invalid block");
            }
        });
    }

    @PluginMethod public void cancel(PluginCall call) {
        main.post(() -> {
            if (trusted() && picker == null) clear();
            call.resolve();
        });
    }

    @PluginMethod public void save(PluginCall call) {
        main.post(() -> {
            if (!trusted() || buffer == null || picker != null) {
                call.reject("Unavailable");
                return;
            }
            try {
                document = buffer.seal();
                picker = call;
                var intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf")
                    .putExtra(Intent.EXTRA_TITLE, "informe-privado.pdf");
                startActivityForResult(call, intent, "selected");
            } catch (RuntimeException failure) {
                picker = null;
                clear();
                call.reject("Unavailable");
            }
        });
    }

    @ActivityCallback private void selected(PluginCall call, ActivityResult result) {
        if (call == null || call != picker) return;
        picker = null;
        main.removeCallbacks(timeout);
        if (result.getResultCode() == Activity.RESULT_CANCELED) {
            clear();
            JSObject response = new JSObject();
            response.put("cancelled", true);
            call.resolve(response);
            return;
        }
        Uri uri = result.getData() == null ? null : result.getData().getData();
        if (!trusted() || result.getResultCode() != Activity.RESULT_OK || uri == null ||
            !"content".equals(uri.getScheme()) || document == null) {
            clear();
            call.reject("Unavailable");
            return;
        }
        // The system picker is the only source of a destination. Never accept a path from JavaScript.
        var resolver = getContext().getContentResolver();
        byte[] pdf = document;
        var owner = buffer;
        buffer = null;
        document = null;
        execute(() -> {
            try (owner; var output = resolver.openOutputStream(uri, "wt")) {
                if (output == null) throw new IOException();
                output.write(pdf);
            } catch (IOException | RuntimeException failure) {
                call.reject("Save failed");
                return;
            }
            JSObject response = new JSObject();
            response.put("saved", true);
            call.resolve(response);
        });
    }

    private void clear() {
        main.removeCallbacks(timeout);
        if (buffer != null) buffer.close();
        buffer = null;
        document = null;
        if (picker != null) picker.reject("Cancelled");
        picker = null;
    }

    @Override protected void handleOnDestroy() {
        clear();
        super.handleOnDestroy();
    }
}
