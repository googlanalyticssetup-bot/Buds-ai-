package com.example.actions

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import java.util.Locale

data class ContactMatch(
    val name: String,
    val number: String
)

/**
 * Finds contacts by Hinglish voice query or spoken phone digits.
 * Designed to pair exclusively with the Safety Gate before calling placeCall().
 */
class SafeCaller(private val context: Context) {

    fun findContactOrNumber(command: String): ContactMatch? {
        val query = extractContactQuery(command)
        if (query.isBlank()) return null

        val digitsOnly = query.filter { it.isDigit() }
        if (digitsOnly.length >= 10) {
            return ContactMatch(name = digitsOnly, number = digitsOnly)
        }

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }

        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )

        var bestContainsMatch: ContactMatch? = null
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                if (nameIdx < 0 || numIdx < 0) return null

                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIdx)?.trim() ?: continue
                    val number = cursor.getString(numIdx)?.trim() ?: continue
                    val lowerName = name.lowercase(Locale.ROOT)
                    if (lowerName == query) {
                        return ContactMatch(name, number)
                    }
                    if (bestContainsMatch == null && (lowerName.contains(query) || query.contains(lowerName))) {
                        bestContainsMatch = ContactMatch(name, number)
                    }
                }
            }
        } catch (_: Exception) {
            return null
        }
        return bestContainsMatch
    }

    fun placeCall(number: String): String {
        val sanitized = number.filter { it.isDigit() || it == '+' }
        if (sanitized.isBlank()) return "Valid phone number nahi mila."

        val hasCallPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED

        val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:$sanitized")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            if (hasCallPerm) "Call laga raha hu." else "Dialer khol raha hu."
        } catch (_: Exception) {
            "Call launch karne me error aaya."
        }
    }

    companion object {
        private val CALL_FILLER_REGEX = Regex(
            "\\b(call|phone|dial|ring|lagao|laga|karo|kar|ko|please|se|baat|milao|do|pe|par)\\b"
        )
        private val SPACE_REGEX = Regex("\\s+")

        fun isCallCommand(rawCommand: String): Boolean {
            val cmd = rawCommand.lowercase(Locale.ROOT).trim()
            return cmd.contains("call") ||
                cmd.contains("phone lagao") ||
                cmd.contains("phone karo") ||
                cmd.contains("ring ") ||
                cmd.contains("dial ")
        }

        fun extractContactQuery(command: String): String {
            return command.lowercase(Locale.ROOT)
                .replace(CALL_FILLER_REGEX, " ")
                .replace(SPACE_REGEX, " ")
                .trim()
        }
    }
}
