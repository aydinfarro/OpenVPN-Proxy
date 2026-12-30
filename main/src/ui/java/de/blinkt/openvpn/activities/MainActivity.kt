/*
 * Copyright (c) 2012-2016 Arne Schwabe
 * Distributed under the GNU GPL v2 with additional terms. For full terms see the file doc/LICENSE.txt
 */
package de.blinkt.openvpn.activities

import android.content.Intent
import androidx.core.view.WindowCompat
import android.net.Uri
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.widget.Toast
import androidx.appcompat.app.AppCompatDelegate
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import de.blinkt.openvpn.R
import de.blinkt.openvpn.core.GlobalPreferences
import de.blinkt.openvpn.fragments.*
import de.blinkt.openvpn.fragments.ImportRemoteConfig.Companion.newInstance
import de.blinkt.openvpn.views.ScreenSlidePagerAdapter

class MainActivity : BaseActivity() {
    private lateinit var mPager: ViewPager2
    private lateinit var mPagerAdapter: ScreenSlidePagerAdapter


    private var phone = false
    override fun onCreate(savedInstanceState: Bundle?) {
        val minimalUi = GlobalPreferences.getMinimalUi()
        phone = !minimalUi && !isAndroidTV
        // The phone home UI is always dark (premium canvas in the reference design).
        if (phone && AppCompatDelegate.getDefaultNightMode() != AppCompatDelegate.MODE_NIGHT_YES)
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        if (phone) setTheme(R.style.HomeTheme)
        super.onCreate(savedInstanceState)
        val view = layoutInflater.inflate(if (phone) R.layout.phone_home else R.layout.main_activity, null)
        if (phone) {
            setSupportActionBar(view.findViewById(R.id.home_toolbar))
            val insetsController = WindowCompat.getInsetsController(window, window.decorView)
            insetsController.isAppearanceLightStatusBars = false
            insetsController.isAppearanceLightNavigationBars = false
        }

        // Instantiate a ViewPager and a PagerAdapter.
        mPager = view.findViewById(R.id.pager)
        val tablayout: TabLayout = view.findViewById(R.id.tab_layout)

        mPagerAdapter = ScreenSlidePagerAdapter(supportFragmentManager, lifecycle, this)

        /* Toolbar and slider should have the same elevation */
        disableToolbarElevation()

        if (phone) {
            mPagerAdapter.addTab(R.string.home_connect, LocalProxyFragment::class.java)
            mPagerAdapter.addTab(R.string.vpn_list_title, VPNProfileList::class.java)
            mPagerAdapter.addTab(R.string.home_activity, GraphFragment::class.java)
            mPagerAdapter.addTab(R.string.generalsettings, GeneralSettings::class.java)
            mPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    supportActionBar?.title = if (position == 0) getString(R.string.home_brand)
                        else mPagerAdapter.getPageTitle(position)
                }
            })
        } else {
            mPagerAdapter.addTab(R.string.minimal_ui, MinimalUI::class.java)
            if (!minimalUi) {
                mPagerAdapter.addTab(R.string.vpn_list_title, VPNProfileList::class.java)
                mPagerAdapter.addTab(R.string.graph, GraphFragment::class.java)
                mPagerAdapter.addTab(R.string.proxy_tab, LocalProxyFragment::class.java)
                mPagerAdapter.addTab(R.string.generalsettings, GeneralSettings::class.java)
                mPagerAdapter.addTab(R.string.faq, FaqFragment::class.java)
                if (SendDumpFragment.getLatestDump(this) != null)
                    mPagerAdapter.addTab(R.string.crashdump, SendDumpFragment::class.java)
            }
            mPagerAdapter.addTab(R.string.openvpn_log, LogFragment::class.java)
            mPagerAdapter.addTab(R.string.about, AboutFragment::class.java)
        }
        mPager.setAdapter(mPagerAdapter)

        val icons = intArrayOf(R.drawable.home_connect, R.drawable.home_profiles,
            R.drawable.home_activity, R.drawable.home_settings)
        TabLayoutMediator(tablayout, mPager, true, false) { tab, position ->
            if (phone) tab.setIcon(icons[position])
            tab.text = mPagerAdapter.getPageTitle(position)
        }.attach()

        setUpEdgeEdgeInsetsListener(view, R.id.root_linear_layout)
        setContentView(view)
    }


    private fun disableToolbarElevation() {
        supportActionBar?.elevation = 0f
    }

    override fun onResume() {
        super.onResume()
        val intent = intent
        if (intent != null) {
            val action = intent.action
            if (Intent.ACTION_VIEW == action) {
                val uri = intent.data
                uri?.let { checkUriForProfileImport(it) }
            }
            val page = intent.getStringExtra("PAGE")
            if ("graph" == page) {
                mPager.currentItem = if (phone || !GlobalPreferences.getMinimalUi()) 2 else 1
            }
            if ("proxy" == page && !GlobalPreferences.getMinimalUi() && !isAndroidTV) {
                mPager.currentItem = 0
            }
            setIntent(null)
        }
    }

    private fun checkUriForProfileImport(uri: Uri) {
        if ("openvpn" == uri.scheme && "import-profile" == uri.host) {
            var realUrl = uri.encodedPath + "?" + uri.encodedQuery
            if (!realUrl.startsWith("/https://")) {
                Toast.makeText(
                    this,
                    "Cannot use openvpn://import-profile/ URL that does not use https://",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            realUrl = realUrl.substring(1)
            startOpenVPNUrlImport(realUrl)
        }
    }

    private fun startOpenVPNUrlImport(url: String) {
        val asImportFrag = newInstance(url)
        asImportFrag.show(supportFragmentManager, "dialog")
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        if (!GlobalPreferences.getMinimalUi())
            menuInflater.inflate(R.menu.main_menu, menu)
        if (phone) {
            menu.findItem(R.id.show_log)?.setIcon(R.drawable.home_log)
            menu.add(0, R.string.faq, 0, R.string.faq)
            menu.add(0, R.string.about, 0, R.string.about)
            if (SendDumpFragment.getLatestDump(this) != null)
                menu.add(0, R.string.crashdump, 0, R.string.crashdump)
        }
        return super.onCreateOptionsMenu(menu)
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val result = super.onPrepareOptionsMenu(menu)
        if (phone) for (index in 0 until menu.size())
            menu.getItem(index).icon?.mutate()?.setTint(getColor(R.color.home_blue))
        return result
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId in listOf(R.string.faq, R.string.about, R.string.crashdump)) {
            startActivity(Intent(this, InformationActivity::class.java).putExtra("section", item.itemId))
            return true
        }
        if (item.itemId == R.id.show_log) {
            val showLog = Intent(this, LogWindow::class.java)
            startActivity(showLog)
            return true
        }
        return super.onOptionsItemSelected(item)
    }
}
