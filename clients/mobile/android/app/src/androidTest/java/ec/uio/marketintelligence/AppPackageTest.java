package ec.uio.marketintelligence;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class AppPackageTest {
    @Test
    public void appContainsTheSharedLogin() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        assertEquals("ec.uio.marketintelligence", context.getPackageName());

        try (BufferedReader index = new BufferedReader(new InputStreamReader(
            context.getAssets().open("public/index.html"), StandardCharsets.UTF_8
        ))) {
            assertTrue(index.lines().anyMatch(line -> line.contains("<title>UIO Market Intelligence</title>")));
        }
    }
}
