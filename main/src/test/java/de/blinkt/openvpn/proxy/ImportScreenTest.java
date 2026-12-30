package de.blinkt.openvpn.proxy;

import android.app.Application;
import android.content.Intent;
import android.os.Looper;
import android.view.View;
import android.widget.EditText;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import de.blinkt.openvpn.R;
import de.blinkt.openvpn.activities.ConfigConverter;
import de.blinkt.openvpn.core.GlobalPreferences;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = Application.class, qualifiers = "w390dp-h844dp-night-mdpi")
public class ImportScreenTest {
    @Test public void reviewProfileAndToggleDetails() throws Exception {
        GlobalPreferences.setInstance(false, false, false);
        Intent intent = new Intent("de.blinkt.openvpn.IMPORT_PROFILE_DATA")
            .putExtra(Intent.EXTRA_TEXT, "client\ndev tun\nremote vpn.example.com 1194\nauth-user-pass\n");
        try (var controller = Robolectric.buildActivity(ConfigConverter.class, intent).setup()) {
            var screen = controller.get();
            View save = screen.findViewById(R.id.import_save_button);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (save.getVisibility() != View.VISIBLE && System.nanoTime() < deadline) {
                Thread.sleep(20);
                Shadows.shadowOf(Looper.getMainLooper()).idle();
            }
            assertEquals(View.VISIBLE, save.getVisibility());
            EditText name = screen.findViewById(R.id.profilename);
            name.setText("Spain");
            View details = screen.findViewById(R.id.import_details);
            assertEquals(View.GONE, details.getVisibility());
            screen.findViewById(R.id.import_toggle).performClick();
            assertEquals(View.VISIBLE, details.getVisibility());
            controller.recreate();
            assertEquals(View.VISIBLE, controller.get().findViewById(R.id.import_details).getVisibility());
            assertEquals("Spain", ((EditText) controller.get().findViewById(R.id.profilename)).getText().toString());
        }
    }
}
