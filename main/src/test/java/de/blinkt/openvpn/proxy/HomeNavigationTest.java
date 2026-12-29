package de.blinkt.openvpn.proxy;

import android.app.Application;
import androidx.compose.ui.platform.ComposeView;

import androidx.viewpager2.widget.ViewPager2;
import com.google.android.material.tabs.TabLayout;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import de.blinkt.openvpn.R;
import de.blinkt.openvpn.activities.MainActivity;
import de.blinkt.openvpn.core.GlobalPreferences;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = Application.class)
public class HomeNavigationTest {
    @Test @Config(qualifiers = "night")
    public void graphShortcutOpensActivityInDarkMode() {
        GlobalPreferences.setInstance(false, false, false);
        android.content.Intent intent = new android.content.Intent().putExtra("PAGE", "graph");
        try (var controller = Robolectric.buildActivity(MainActivity.class, intent).setup()) {
            ViewPager2 pager = controller.get().findViewById(R.id.pager);
            assertEquals(2, pager.getCurrentItem());
        }
    }

    @Test public void opensOnComposeDashboardAndNavigates() {
        GlobalPreferences.setInstance(false, false, false);
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity home = controller.get();
            TabLayout tabs = home.findViewById(R.id.tab_layout);
            assertEquals(4, tabs.getTabCount());
            ViewPager2 pager = home.findViewById(R.id.pager);
            assertEquals(0, pager.getCurrentItem());
            ComposeView connect = home.findViewById(R.id.connect_compose);
            assertNotNull(connect);
            assertTrue(connect.getHasComposition());
            home.showServers();
            assertEquals(1, pager.getCurrentItem());
            home.showHome();
            assertEquals(0, pager.getCurrentItem());
            tabs.getTabAt(1).select();
            assertEquals(1, pager.getCurrentItem());
            tabs.getTabAt(2).select();
            assertEquals(2, pager.getCurrentItem());
            tabs.getTabAt(3).select();
            assertEquals(3, pager.getCurrentItem());
        }
    }
}
