package com.tapuseai.security

/**
 * Pure-Kotlin parser for `dumpsys window windows` scoped strictly to a single [displayId].
 * Used by VirtualDisplayUserService (uid=2000) to detect Android FLAG_SECURE windows
 * and sensitive foreground packages on the hidden VirtualDisplay before any frame is captured.
 */
object DisplayWindowSecurityParser {

    /** android.view.WindowManager.LayoutParams.FLAG_SECURE = 0x00002000 */
    const val FLAG_SECURE_MASK: Long = 0x00002000L

    data class DisplaySecuritySnapshot(
        val displayId: Int,
        val hasSecureWindow: Boolean = false,
        val activePackages: List<String> = emptyList(),
        val sensitivePackage: String? = null,
        val secureWindowOwner: String? = null
    ) {
        val isBlocked: Boolean get() = hasSecureWindow || sensitivePackage != null

        fun blockedReason(): String? = when {
            sensitivePackage != null -> SensitiveAppPolicy.blockedReasonForPackage(sensitivePackage)
            hasSecureWindow -> {
                val ownerPart = secureWindowOwner?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                "BLOCKED_SECURITY_GATE: FLAG_SECURE protected window detected on display #$displayId$ownerPart. Screenshots and UI inspection are blocked."
            }
            else -> null
        }

        fun encode(): String {
            val pkgs = activePackages.joinToString(",")
            return "displayId=$displayId|secure=$hasSecureWindow|sensitive=${sensitivePackage.orEmpty()}|secureOwner=${secureWindowOwner.orEmpty()}|pkgs=$pkgs"
        }

        companion object {
            fun decode(raw: String?): DisplaySecuritySnapshot? {
                if (raw.isNullOrBlank()) return null
                val map = raw.split('|')
                    .mapNotNull { part ->
                        val idx = part.indexOf('=')
                        if (idx <= 0) null else part.substring(0, idx) to part.substring(idx + 1)
                    }
                    .toMap()
                val dispId = map["displayId"]?.toIntOrNull() ?: return null
                val secure = map["secure"] == "true"
                val sensitive = map["sensitive"]?.takeIf { it.isNotBlank() }
                val secureOwner = map["secureOwner"]?.takeIf { it.isNotBlank() }
                val pkgs = map["pkgs"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
                return DisplaySecuritySnapshot(
                    displayId = dispId,
                    hasSecureWindow = secure,
                    activePackages = pkgs,
                    sensitivePackage = sensitive,
                    secureWindowOwner = secureOwner
                )
            }
        }
    }

    private val WINDOW_HEADER_REGEX = Regex("^\\s*Window\\s+#\\d+\\s+Window\\{[^}]*\\s+([^}\\s]+)\\}:")
    private val NON_WINDOW_SECTION_REGEX = Regex("^\\s*(?:Hiding System Alert Windows:|mCurrentFocus=|mGlobalConfiguration=|WindowContextListenerController|WINDOW MANAGER )")
    private val DISPLAY_ID_REGEX = Regex("\\b(?:mDisplayId|displayId)=(\\d+)\\b")
    private val OWNER_PKG_REGEX = Regex("\\bmOwnerPackageName=([A-Za-z0-9_\\.]+)")
    private val ATTR_PKG_REGEX = Regex("\\bpackage=([A-Za-z0-9_\\.]+)")
    // Matches `fl=` clauses inside WindowManager.LayoutParams.toString() (Android 11-16 prints symbolic
    // flag names like `fl=LAYOUT_IN_SCREEN LAYOUT_INSET_DECOR SECURE HARDWARE_ACCELERATED`, while older
    // builds or Samsung One UI print hex like `fl=#81812100`, `fl=0x00002000`, or `fl=81812100`).
    // NOTE: Android ART's ICU regex engine rejects unescaped literal `}` outside character classes!
    private val FL_CLAUSE_REGEX = Regex("(?:^|[\\s\\{,])fl=([^\\n\\r\\}]+?)(?=\\s+[a-zA-Z_][a-zA-Z0-9_]*=|\\s*\\}|\\r|\\n|$)")
    private val SYMBOLIC_SECURE_TOKEN_REGEX = Regex("\\b(?:FLAG_)?SECURE\\b")
    private val HEX_TOKEN_REGEX = Regex("^(?:0x|#)?([0-9a-fA-F]+)$")
    private val SECURE_PROP_REGEX = Regex("\\b(?:m?isSecure(?:Locked)?|mSecure)=true\\b", RegexOption.IGNORE_CASE)
    private val FLAGS_BRACKET_SECURE_REGEX = Regex("\\bflags=\\[[^\\]]*\\b(?:FLAG_)?SECURE\\b[^\\]]*\\]", RegexOption.IGNORE_CASE)

    /**
     * Parses raw `dumpsys window windows` stdout and reports security state for [targetDisplayId].
     */
    fun parseDumpsysWindows(dumpsysOutput: String, targetDisplayId: Int): DisplaySecuritySnapshot {
        if (dumpsysOutput.isBlank() || targetDisplayId < 0) {
            return DisplaySecuritySnapshot(displayId = targetDisplayId)
        }

        val blocks = splitWindowBlocks(dumpsysOutput)
        val activePackages = LinkedHashSet<String>()
        var hasSecure = false
        var secureOwner: String? = null
        var sensitivePkg: String? = null

        for (block in blocks) {
            val dispMatch = DISPLAY_ID_REGEX.find(block) ?: continue
            val blockDisplayId = dispMatch.groupValues[1].toIntOrNull() ?: continue
            if (blockDisplayId != targetDisplayId) continue

            // Skip hidden/gone windows (mViewVisibility=0x8 is View.GONE, 0x4 is INVISIBLE)
            val isGoneOrInvisible = block.contains("mViewVisibility=0x8") ||
                block.contains("mViewVisibility=0x4") ||
                block.contains("isVisible=false") ||
                (block.contains("isOnScreen=false") && !block.contains("mHasSurface=true"))
            if (isGoneOrInvisible) continue

            val pkg = extractPackageName(block)
            if (!pkg.isNullOrBlank()) {
                activePackages.add(pkg)
                if (sensitivePkg == null && SensitiveAppPolicy.isSensitivePackage(pkg)) {
                    sensitivePkg = pkg
                }
            }

            if (blockHasFlagSecure(block)) {
                hasSecure = true
                if (secureOwner == null) {
                    secureOwner = pkg
                }
            }
        }

        return DisplaySecuritySnapshot(
            displayId = targetDisplayId,
            hasSecureWindow = hasSecure,
            activePackages = activePackages.toList(),
            sensitivePackage = sensitivePkg,
            secureWindowOwner = secureOwner
        )
    }

    internal fun blockHasFlagSecure(block: String): Boolean {
        if (block.contains("FLAG_SECURE", ignoreCase = true)) return true
        if (SECURE_PROP_REGEX.containsMatchIn(block)) return true
        if (FLAGS_BRACKET_SECURE_REGEX.containsMatchIn(block)) return true

        // Check `fl=` clauses in mAttrs (handles both Android 11-16 symbolic `fl=... SECURE ...`
        // and legacy hex `fl=#81812100` / `fl=0x00002000`, without false-matching `ty=SECURE_SYSTEM_OVERLAY`
        // or `pfl=` private flags).
        for (m in FL_CLAUSE_REGEX.findAll(block)) {
            val clause = m.groupValues[1].trim()
            if (clause.isEmpty()) continue
            if (SYMBOLIC_SECURE_TOKEN_REGEX.containsMatchIn(clause)) {
                return true
            }
            val firstToken = clause.substringBefore(' ').trim()
            val hexMatch = HEX_TOKEN_REGEX.matchEntire(firstToken)
            if (hexMatch != null) {
                val hasHexPrefix = firstToken.startsWith("#") || firstToken.startsWith("0x", ignoreCase = true)
                val digits = hexMatch.groupValues[1]
                // Require explicit hex prefix, at least one decimal digit, or strictly lowercase hex
                // (Integer.toHexString produces lowercase [0-9a-f]+; symbolic flag names are UPPERCASE).
                val isLowercaseHex = digits.all { it in 'a'..'f' }
                if (hasHexPrefix || digits.any { it.isDigit() } || isLowercaseHex) {
                    val parsed = digits.toLongOrNull(16)
                    if (parsed != null && (parsed and FLAG_SECURE_MASK) != 0L) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun extractPackageName(block: String): String? {
        OWNER_PKG_REGEX.find(block)?.groupValues?.getOrNull(1)?.let { return it }
        ATTR_PKG_REGEX.find(block)?.groupValues?.getOrNull(1)?.let { return it }
        val firstLine = block.lineSequence().firstOrNull().orEmpty()
        val headerTarget = WINDOW_HEADER_REGEX.find(firstLine)?.groupValues?.getOrNull(1)
        if (!headerTarget.isNullOrBlank()) {
            val pkg = headerTarget.substringBefore('/')
            if (pkg.contains('.')) return pkg
        }
        return null
    }

    private fun splitWindowBlocks(output: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        for (line in output.lineSequence()) {
            if (WINDOW_HEADER_REGEX.containsMatchIn(line)) {
                if (current.isNotEmpty()) {
                    result.add(current.toString())
                    current.clear()
                }
                current.appendLine(line)
                continue
            }
            if (current.isNotEmpty()) {
                if (NON_WINDOW_SECTION_REGEX.containsMatchIn(line)) {
                    result.add(current.toString())
                    current.clear()
                } else {
                    current.appendLine(line)
                }
            }
        }
        if (current.isNotEmpty()) {
            result.add(current.toString())
        }
        return result
    }
}
