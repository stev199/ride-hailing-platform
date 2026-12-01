package com.ridehailing.backend.rides

import com.ridehailing.backend.auth.User

/**
 * P9-5 ride receipt (spec: PDF receipt re-download). Self-hosted, NO paid
 * services and NO PDF library - the PDF is hand-assembled (PDF 1.4, one Letter
 * page, base-14 Helvetica; a ~40-line file needs no more).
 *
 * HONEST v1 scope:
 * - COMPLETED rides only (409 receipt_not_ready otherwise - a REQUESTED ride
 *   has no fare to receipt).
 * - Participant-only (the ride's rider or driver; 403 receipt_forbidden -
 *   admins read the trip through the admin surfaces, not the personal receipt).
 * - ASCII-only text (Helvetica WinAnsi has no Arabic/CJK glyphs): names are
 *   sanitized to '?' per non-ASCII code point. The receipt is an ASCII SKD
 *   (subtotal/discount/charged), locale-neutral by construction.
 * - The rebook shortcut needs NO backend: the rider client prefills booking
 *   from the ride detail it already reads (GET /v1/rides/{id}).
 */
class ReceiptService(
    private val rides: RideStore,
    private val clock: () -> java.time.Instant = java.time.Instant::now,
) {
    sealed class ReceiptResult {
        data class Pdf(val bytes: ByteArray, val ride: Ride) : ReceiptResult()
        data class Error(val status: Int, val code: String) : ReceiptResult()
    }

    fun receiptFor(requester: User, rideId: String): ReceiptResult {
        val ride = rides.byId(rideId) ?: return ReceiptResult.Error(404, "ride_not_found")
        val isParticipant = ride.riderId == requester.id || (ride.driverId != null && ride.driverId == requester.id)
        if (!isParticipant) return ReceiptResult.Error(403, "receipt_forbidden")
        if (ride.status != RideStatus.COMPLETED) return ReceiptResult.Error(409, "receipt_not_ready")
        return ReceiptResult.Pdf(renderPdf(ride), ride)
    }

    // ------------------------- PDF assembly -------------------------

    companion object {
        /** Escapes the PDF string-literal specials (backslash, parens). */
        private fun escape(text: String): String = buildString {
            for (ch in text) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '(' -> append("\\(")
                    ')' -> append("\\)")
                    else -> append(ch)
                }
            }
        }

        /** ASCII-sanitizes (non-ASCII code points -> '?') so the base-14 font stays valid. */
        private fun ascii(text: String): String = text.map { if (it.code in 32..126) it else '?' }.joinToString("")

        /** Money: minor units -> "12.34". */
        private fun money(minor: Long): String = "%d.%02d".format(minor / 100, minor % 100)
    }

    private fun renderPdf(ride: Ride): ByteArray {
        val issued = java.time.Instant.ofEpochSecond(ride.updatedAtEpochSec.takeIf { it > 0 } ?: clock().epochSecond)
        val lines = listOf(
            "RIDE RECEIPT",
            "Ride: ${ride.id}",
            "Date: $issued",
            "City: ${ride.city}    Ride type: ${ride.rideType}",
            "From: ${ride.pickupName ?: "(${ride.pickupLat}, ${ride.pickupLon})"}",
            "To:   ${ride.dropoffName ?: "(${ride.dropoffLat}, ${ride.dropoffLon})"}",
            "Payment method: ${ride.paymentMethod}",
            "----------------------------------------",
            "Subtotal (quoted fare):  ${ride.quoteCurrency} ${money(ride.quoteAmountMinor)}",
            "Promo discount:         -${ride.quoteCurrency} ${money(ride.discountMinor)}",
            "Charged:                 ${ride.quoteCurrency} ${money(ride.chargeAmountMinor)}",
            "----------------------------------------",
            "Status: COMPLETED",
            "Self-hosted platform receipt - no third-party processors.",
        ).map { ascii(it) }

        // Content stream: 11pt Helvetica, one line per row, 40pt margins.
        val stream = buildString {
            append("BT\n/F1 11 Tf\n40 752 Td\n14 TL\n")
            lines.forEachIndexed { i, line ->
                if (i == 0) {
                    append("/F1 16 Tf\n")
                    append("(${escape(line)}) Tj\n")
                    append("/F1 11 Tf\n")
                } else {
                    append("(${escape(line)}) Tj\nT*\n")
                }
            }
            append("ET\n")
        }

        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] " +
                "/Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
            "<< /Length ${stream.toByteArray().size} >>\nstream\n$stream\nendstream",
        )

        // PDF with a proper xref table (byte offsets computed while concatenating).
        val out = java.io.ByteArrayOutputStream()
        var offset = 0
        val offsets = mutableListOf<Int>()
        fun write(text: String) {
            val bytes = text.toByteArray()
            offset += bytes.size
            out.write(bytes)
        }
        write("%PDF-1.4\n")
        objects.forEachIndexed { index, body ->
            offsets.add(offset)
            write("${index + 1} 0 obj\n$body\nendobj\n")
        }
        val xrefStart = offset
        val xref = buildString {
            append("xref\n0 ${objects.size + 1}\n")
            append("0000000000 65535 f \n")
            offsets.forEach { append("%010d 00000 n \n".format(it)) }
            append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xrefStart\n%%EOF\n")
        }
        write(xref)
        return out.toByteArray()
    }
}
