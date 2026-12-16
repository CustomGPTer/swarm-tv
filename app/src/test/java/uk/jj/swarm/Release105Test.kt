package uk.jj.swarm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.jj.swarm.engine.PlainHttp
import uk.jj.swarm.engine.VpnCheck

/** Swarm TV 1.0.5 security fixes: plain http:// warnings and VPN apps that don't hide you. */
class Release105Test {
    @Test fun httpAddressesOutsideTheHomeNetworkAreFlagged() {
        assertTrue(PlainHttp.risky("http://example.com/search?q={query}"))
        assertTrue(PlainHttp.risky("http://172.32.0.1/api"))
        assertFalse(PlainHttp.risky("https://example.com/"))
        assertFalse(PlainHttp.risky("http://192.168.1.20:9117/api/v2.0/indexers/all/results/torznab"))
        assertFalse(PlainHttp.risky("http://10.0.0.5:9696/"))
        assertFalse(PlainHttp.risky("http://jackett.local:9117/"))
    }

    @Test fun aLeakyVpnIsMarked() {
        VpnCheck.state = 2; assertTrue(VpnCheck.leaky)
        VpnCheck.state = 3; assertFalse(VpnCheck.leaky)
        VpnCheck.state = 0
    }
}
