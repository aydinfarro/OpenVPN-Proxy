package de.blinkt.openvpn.activities

import android.os.Bundle
import android.view.View
import de.blinkt.openvpn.R
import de.blinkt.openvpn.fragments.AboutFragment
import de.blinkt.openvpn.fragments.FaqFragment
import de.blinkt.openvpn.fragments.SendDumpFragment
import de.blinkt.openvpn.views.ScreenSlidePagerAdapter

class InformationActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val view = layoutInflater.inflate(R.layout.main_activity, null)
        view.findViewById<View>(R.id.tab_layout).visibility = View.GONE
        val titleId = intent.getIntExtra("section", R.string.faq)
        val page = when (titleId) {
            R.string.about -> AboutFragment::class.java
            R.string.crashdump -> SendDumpFragment::class.java
            else -> FaqFragment::class.java
        }
        setTitle(titleId)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        view.findViewById<androidx.viewpager2.widget.ViewPager2>(R.id.pager).adapter =
            ScreenSlidePagerAdapter(supportFragmentManager, lifecycle, this).apply { addTab(titleId, page) }
        setUpEdgeEdgeInsetsListener(view)
        setContentView(view)
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }
}
