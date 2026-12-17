// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.zanderp.opencfmoto

import org.junit.Assert.assertEquals
import org.junit.Test

class DvrClipsTest {
    // As the Voge DVR answered on 15 Dec 2026 (browser screenshots in Desktop\RideScreen\Dashcam).
    private val xml = """<DCIM>
<file>
<name>/SD/Normal/F/FILE261206-115440-001177F.MP4</name>
<format size="1920x1080" fps="30" time="60.2">MP4</format>
<size>83361792</size>
<attr>RW</attr>
<time>2026-12-06 11:54:40</time>
</file>
<file>
<name>/SD/Normal/F/FILE261206-115540-001178F.MP4</name>
<format size="1920x1080" fps="30" time="60.2">MP4</format>
<size>83427328</size>
<attr>RW</attr>
<time>2026-12-06 11:55:40</time>
</file>
<amount>2</amount>
</DCIM>"""

    @Test fun parsesTheDvrList() {
        val l = DvrClips.parse(xml, false)
        assertEquals(2, l.size)
        assertEquals("/SD/Normal/F/FILE261206-115440-001177F.MP4", l[0].path)
        assertEquals(60.2, l[0].seconds, 0.001)
        assertEquals(83361792L, l[0].size)
        assertEquals("2026-12-06 11:55:40", l[1].time)
    }

    @Test fun rearPathSwapsFolderAndSuffix() {
        val c = DvrClips.parse(xml, false)[0]
        assertEquals("/SD/Normal/R/FILE261206-115440-001177R.MP4", c.pathFor(true))
        assertEquals("FILE261206-115440-001177R.MP4", c.fileName(true))
        val e = DvrClips.Clip("/SD/Event/F/EMER261210-161802-001384F.MP4", "", 60.2, 1, true)
        assertEquals("/SD/Event/R/EMER261210-161802-001384R.MP4", e.pathFor(true))
    }
}
