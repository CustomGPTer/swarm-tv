package uk.jj.swarm.engine

/** Swarm TV 1.0.5: plain (http) web addresses that leave the home network can be read along the way. */
object PlainHttp {
    /** True for http:// addresses that aren't on this home network (192.168.x, 10.x, 172.16–31.x, .local, localhost). */
    fun risky(url: String): Boolean {
        val u = url.trim()
        if (!u.startsWith("http://", true)) return false
        val host = try { java.net.URI(u).host?.lowercase() } catch (e: Exception) { null } ?: return true
        return !isLocal(host)
    }

    fun isLocal(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa")) return true
        val p = host.split('.').mapNotNull { it.toIntOrNull() }
        if (p.size != 4 || host.count { it == '.' } != 3) return false
        return p[0] == 10 || p[0] == 127 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31) || (p[0] == 169 && p[1] == 254)
    }

    /** The https:// form of [url] if the site answers on it (through the VPN), otherwise null. Call off the main thread. */
    fun httpsWorks(url: String): String? {
        val s = "https://" + url.trim().substring(7)
        return uk.jj.swarm.search.Http.get(s, fast = true).let { if (it.code in 200..499) s else null }
    }

    const val WARNING = "This address starts with http://, so it isn't encrypted. Your VPN company (or your internet provider, if the VPN drops) can see what you search for through it. Use https:// if the site has it."
}
