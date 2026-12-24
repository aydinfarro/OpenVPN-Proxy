package de.blinkt.openvpn.proxy;

import android.app.Application;
import android.content.Context;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import de.blinkt.openvpn.R;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = Application.class)
public class LocalProxyLayoutTest {
    @Test public void proxyScreenInflatesWithApplicationTheme() {
        Context context = new ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.blinkt);
        View screen = LayoutInflater.from(context).inflate(R.layout.local_proxy, null);
        assertEquals("10808", ((EditText)screen.findViewById(R.id.proxy_socks_port)).getText().toString());
        assertEquals("10809", ((EditText)screen.findViewById(R.id.proxy_http_port)).getText().toString());
        assertFalse(screen.findViewById(R.id.proxy_apply).isEnabled());
        assertNotNull(screen.findViewById(R.id.proxy_only));
    }
}
