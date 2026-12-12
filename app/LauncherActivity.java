package jp.kinako.house;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

import java.io.File;
import java.io.FileInputStream;
import java.util.Properties;

// Entry point from the home-screen icon (audit v1.6 S4/B4). This
// activity has no WebView and is the only exported one; it forwards
// to the first visible tab and finishes. That keeps every tab
// activity unexported (other apps cannot start them, e.g. to wipe a
// tab's sign-in) and avoids opening a hidden Tab1 after tab 1 has
// been closed.
public final class LauncherActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int target = firstVisibleSlot();
        Intent intent = new Intent(this, classForTab(target));
        intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
        finish();
    }

    private int firstVisibleSlot() {
        try {
            File f = new File(getFilesDir(), "tabs.properties");
            if (f.exists()) {
                Properties p = new Properties();
                FileInputStream in = new FileInputStream(f);
                p.load(in);
                in.close();
                String raw = p.getProperty("slots");
                if (raw != null) {
                    for (String part : raw.split(",")) {
                        int n = Integer.parseInt(part.trim());
                        if (n >= 1 && n <= BaseTabActivity.MAX_SLOTS) {
                            return n;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return 1;
    }

    private static Class<?> classForTab(int i) {
        switch (i) {
            case 2: return Tab2Activity.class;
            case 3: return Tab3Activity.class;
            case 4: return Tab4Activity.class;
            case 5: return Tab5Activity.class;
            case 6: return Tab6Activity.class;
            case 7: return Tab7Activity.class;
            case 8: return Tab8Activity.class;
            default: return Tab1Activity.class;
        }
    }
}
