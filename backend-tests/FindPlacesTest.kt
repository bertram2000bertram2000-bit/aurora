// Host test for find_places with fake map servers (down, half-down, slow translation). Needs a real org.json (not Android's) and the stubs used for type-checking.
import com.aurora.agent.model.GeoPoint
import com.aurora.agent.model.ModelEvent
import com.aurora.agent.provider.ApiException
import com.aurora.agent.tools.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.URLDecoder

class Fake(val overpass: (String) -> JSONObject?, val nominatim: JSONObject, val slowTranslateMs: Long = 0) : GeoHttp {
    val log = ArrayList<String>()
    override suspend fun get(url: String, headers: Map<String, String>, readMs: Int): JSONObject {
        synchronized(log) { log += (if (url.contains("overpass")) "overpass Q=" + URLDecoder.decode(url.substringAfter("data="), "UTF-8") else url.substringBefore('?').substringAfter("//")) }
        return when {
            url.contains("overpass") -> overpass(URLDecoder.decode(url.substringAfter("data="), "UTF-8")) ?: throw ApiException("Network error: timeout")
            url.contains("nominatim") && url.contains("reverse") -> JSONObject("""{"address":{"country_code":"de"}}""")
            url.contains("nominatim") -> nominatim
            url.contains("mymemory") -> { delay(slowTranslateMs); JSONObject("""{"responseStatus":200,"responseData":{"translatedText":"Bäckerei"}}""") }
            else -> throw ApiException("unexpected $url")
        }
    }
    override suspend fun post(url: String, headers: Map<String, String>, body: JSONObject, readMs: Int): JSONObject = throw ApiException("no")
}

val cafeEl = """{"elements":[{"type":"node","id":1,"lat":54.3845,"lon":10.1320,"tags":{"amenity":"cafe","name":"Café Nord"}}]}"""
val nomi = """{"data":[{"lat":"54.3850","lon":"10.1330","name":"Kaffeehaus Süd","display_name":"Kaffeehaus Süd, Kiel, Deutschland"}]}"""
fun tools(h: GeoHttp) = LocationTools({ GeoFix(GeoPoint(54.384345, 10.131643), 10f, "gps", 0) }, { null }, h)
suspend fun call(t: LocationTools, args: String) = t.execute(ModelEvent.ToolCall("1", "find_places", args))

fun main(): Unit = runBlocking {
    val args = """{"near_lat":54.384345,"near_lng":10.131643,"queries":["cafe","Konditorei","Bäckerei"],"radius_m":2000,"limit":10}"""
    run { // 1. Overpass down everywhere: the name search must still deliver
        val f = Fake({ null }, JSONObject(nomi)); val t0 = System.currentTimeMillis()
        val r = call(tools(f), args)
        println("1) error=${r.isError} in ${System.currentTimeMillis() - t0} ms: ${r.output.lines().take(3)}")
        check(!r.isError && r.output.contains("Kaffeehaus")) { "scenario 1" }
    }
    run { // 2. fast exact query works, wide query fails: result, no error
        val f = Fake({ q -> if (!q.contains("~")) JSONObject(cafeEl) else null }, JSONObject("""{"data":[]}"""))
        val r = call(tools(f), args)
        println("2) error=${r.isError}: ${r.output.lines().take(2)}")
        check(!r.isError && r.output.contains("Café Nord")) { "scenario 2" }
        f.log.filter { it.startsWith("overpass") }.forEach { println("   " + it.take(420)) }
    }
    run { // 3. everything down: a clear error, not "nothing found"
        val f = Fake({ null }, JSONObject("""{"data":[]}"""))
        val r = call(tools(f), args)
        println("3) error=${r.isError}: ${r.output.take(160)}")
        check(r.isError && r.output.contains("didn't answer")) { "scenario 3" }
    }
    run { // 4. translation very slow: the result must not wait for it
        val f = Fake({ _ -> JSONObject(cafeEl) }, JSONObject("""{"data":[]}"""), slowTranslateMs = 12_000); val t0 = System.currentTimeMillis()
        val r = call(tools(f), args)
        val dt = System.currentTimeMillis() - t0
        println("4) error=${r.isError} in $dt ms")
        check(!r.isError && dt < 4_500) { "waited $dt" }
    }
    println("ALL OK")
    kotlin.system.exitProcess(0)
}
