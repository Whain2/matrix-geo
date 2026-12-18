package org.matrixgeo.data

import org.matrixgeo.matrix.Fix
import java.time.Instant
import java.util.Locale

/**
 * Трек в GPX 1.1 для карт и навигаторов. Погрешность и заряд в GPX не предусмотрены,
 * они идут в extensions со своим пространством имён: программы, которые его не
 * знают, точки всё равно читают.
 */
object Gpx {
    private const val NS = "https://matrixgeo.org/gpx/1"

    fun write(name: String, fixes: List<Fix>, out: Appendable) {
        out.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        out.append(
            "<gpx version=\"1.1\" creator=\"matrix_geo\" xmlns=\"http://www.topografix.com/GPX/1/1\" " +
                "xmlns:mg=\"$NS\">\n",
        )
        out.append("  <trk>\n    <name>").append(escape(name)).append("</name>\n    <trkseg>\n")
        for (f in fixes.sortedBy { it.ts }) {
            out.append("      <trkpt lat=\"").append(coord(f.point.lat))
                .append("\" lon=\"").append(coord(f.point.lon)).append("\">")
            out.append("<time>").append(Instant.ofEpochMilli(f.ts).toString()).append("</time>")
            if (f.point.accuracyM != null || f.battery != null) {
                out.append("<extensions>")
                f.point.accuracyM?.let {
                    out.append("<mg:acc>").append(String.format(Locale.ROOT, "%.1f", it)).append("</mg:acc>")
                }
                f.battery?.let { out.append("<mg:battery>").append(it.toString()).append("</mg:battery>") }
                out.append("</extensions>")
            }
            out.append("</trkpt>\n")
        }
        out.append("    </trkseg>\n  </trk>\n</gpx>\n")
    }

    fun toString(name: String, fixes: List<Fix>): String = StringBuilder().also { write(name, fixes, it) }.toString()

    private fun coord(v: Double) = String.format(Locale.ROOT, "%.7f", v)

    // Амперсанд первым: иначе он испортил бы уже подставленные &lt; и &quot;.
    private fun escape(s: String) = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
}
