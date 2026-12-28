package ec.uio.marketintelligence;

import android.content.Intent;
import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Cold starts have no pending verifier. Scrub before Bridge reads getIntent().
        setIntent(new Intent(Intent.ACTION_MAIN));
        registerPlugin(UIOOAuth.class);
        registerPlugin(UIOReport.class);
        super.onCreate(savedInstanceState);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        // Never broadcast a callback to generic Capacitor or Cordova listeners.
        super.onNewIntent(new Intent(Intent.ACTION_MAIN));
        if (bridge == null || intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return;
        var handle = bridge.getPlugin("UIOOAuth");
        if (handle != null && handle.getInstance() instanceof UIOOAuth plugin) {
            plugin.receive(intent.getDataString());
        }
    }
}
