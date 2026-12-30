package ec.uio.marketintelligence;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.verify.domain.DomainVerificationManager;
import android.content.pm.verify.domain.DomainVerificationUserState;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.webkit.WebView;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.WebViewListener;
import com.getcapacitor.annotation.CapacitorPlugin;

@CapacitorPlugin(name = "UIOOAuth")
public final class UIOOAuth extends Plugin {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable timeout = () -> abort("OAuth expired");
    private PluginCall pending;
    private OAuthAttempt attempt;

    @Override
    public void load() {
        bridge.addWebViewListener(new WebViewListener() {
            @Override public void onPageStarted(WebView view) {
                abort("OAuth cancelled");
            }
        });
    }

    @Override
    public Boolean shouldOverrideLoad(Uri url) {
        // Block Capacitor's automatic handoff of arbitrary external navigations.
        return !"https".equals(url.getScheme()) || !"localhost".equals(url.getEncodedAuthority());
    }

    @PluginMethod
    public void available(PluginCall call) {
        main.post(() -> {
            JSObject result = new JSObject();
            result.put("available", verified());
            call.resolve(result);
        });
    }

    @PluginMethod
    public void open(PluginCall call) {
        main.post(() -> {
            if (pending != null || getActivity().isDestroyed() || getActivity().isFinishing()) {
                call.reject("OAuth unavailable");
                return;
            }
            try {
                String url = call.getString("url");
                var candidate = new OAuthAttempt(BuildConfig.AUTH_HOST, BuildConfig.CALLBACK_HOST,
                    url, call.getString("state"), SystemClock.elapsedRealtime());
                if (!verified()) {
                    call.reject("OAuth unavailable");
                    return;
                }
                // Resolve a general browser, never an app claiming the provider's domain.
                var browser = new Intent(Intent.ACTION_VIEW, Uri.parse("https://browser.invalid/"))
                    .addCategory(Intent.CATEGORY_BROWSABLE);
                var target = getActivity().getPackageManager().resolveActivity(browser,
                    PackageManager.MATCH_DEFAULT_ONLY | PackageManager.GET_RESOLVED_FILTER);
                if (target == null || target.filter == null || target.filter.countDataAuthorities() != 0
                        || !target.filter.hasDataScheme("https")) {
                    call.reject("OAuth unavailable");
                    return;
                }
                browser.setPackage(target.activityInfo.packageName);
                browser.setData(Uri.parse(url));
                getActivity().startActivity(browser);
                pending = call;
                attempt = candidate;
                main.postDelayed(timeout, OAuthAttempt.TIMEOUT_MS);
            } catch (RuntimeException invalid) {
                call.reject("OAuth unavailable");
            }
        });
    }

    private boolean verified() {
        if (Build.VERSION.SDK_INT < 31 || BuildConfig.CALLBACK_HOST.isEmpty()) return false;
        try {
            var manager = getActivity().getSystemService(DomainVerificationManager.class);
            if (manager == null) return false;
            var state = manager.getDomainVerificationUserState(getActivity().getPackageName());
            return state != null && state.isLinkHandlingAllowed()
                && Integer.valueOf(DomainVerificationUserState.DOMAIN_STATE_VERIFIED)
                    .equals(state.getHostToStateMap().get(BuildConfig.CALLBACK_HOST));
        } catch (PackageManager.NameNotFoundException | RuntimeException unavailable) {
            return false;
        }
    }

    // Only MainActivity can route a warm callback. No saved calls or intent replay.
    void receive(String url) {
        if (pending == null || !verified()) return;
        String callback = attempt.consume(url, SystemClock.elapsedRealtime());
        if (callback == null) return;
        PluginCall call = clear();
        JSObject response = new JSObject();
        response.put("callbackUrl", callback);
        call.resolve(response);
    }

    @PluginMethod
    public void cancel(PluginCall call) {
        main.post(() -> {
            abort("OAuth cancelled");
            call.resolve();
        });
    }

    @Override
    protected void handleOnDestroy() {
        abort("OAuth cancelled");
        super.handleOnDestroy();
    }

    private PluginCall clear() {
        main.removeCallbacks(timeout);
        var call = pending;
        pending = null;
        attempt = null;
        return call;
    }

    private void abort(String reason) {
        if (pending != null) clear().reject(reason);
    }
}
