package dev.jaganet.server.http

import dev.jaganet.api.OkRes
import dev.jaganet.api.Role
import dev.jaganet.server.forbidden
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post

/** Owner-only server monitoring. */
fun Route.monitorApi(s: Services) {
    get("/admin/monitor") {
        if (call.principal(s).user.role != Role.OWNER) throw forbidden()
        call.respond(s.monitor.overview(call.request.queryParameters["range"] ?: "24h", call.apiLang()))
    }
    // The status page in one request: ?range=1h|24h|7d|30d&open=<server ids with their charts open>.
    get("/admin/servers/overview") {
        if (call.principal(s).user.role != Role.OWNER) throw forbidden()
        val open = call.request.queryParameters["open"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.take(50).toSet()
        call.respond(s.serversOverview.get(call.request.queryParameters["range"], open, call.apiLang()))
    }
    // Live graph for the admin topology view: clients, balancers, exits, hop edges, 24h incidents.
    get("/admin/topology") {
        if (call.principal(s).user.role != Role.OWNER) throw forbidden()
        call.respond(s.topology.get(call.apiLang()))
    }
    post("/admin/monitor/test") {
        if (call.principal(s).user.role != Role.OWNER) throw forbidden()
        s.monitor.testAlert()
        call.respond(OkRes())
    }
    // Per-node RTT time series: ?range=1h|6h|24h|7d|30d
    get("/admin/nodes/{id}/latency") {
        if (call.principal(s).user.role != Role.OWNER) throw forbidden()
        call.respond(s.latency.series(call.parameters["id"]!!, call.request.queryParameters["range"]))
    }
    // Open and recent latency incidents with cause and evidence. ?nodeId=&status=open|resolved
    get("/admin/latency/incidents") {
        if (call.principal(s).user.role != Role.OWNER) throw forbidden()
        val nodeId = call.request.queryParameters["nodeId"]?.trim()?.takeIf { it.isNotEmpty() }
        val status = call.request.queryParameters["status"]?.trim()?.takeIf { it == "open" || it == "resolved" }
        call.respond(dev.jaganet.server.monitor.LatencyIncidentsRes(s.latency.incidents(nodeId, status)))
    }
}
