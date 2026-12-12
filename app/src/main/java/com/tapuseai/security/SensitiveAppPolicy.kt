package com.tapuseai.security

/**
 * Code-layer hard security gate for sensitive/protected Android packages.
 *
 * Banking, brokerage/trading, digital government identity, crypto wallet,
 * 2FA authenticator, and password manager apps are strictly blocked across
 * node filtering, screenshot capture, app launching, and notification triage.
 * Cannot be overridden by LLM prompts or indirect prompt injection.
 */
object SensitiveAppPolicy {

    /**
     * Exact package names strictly excluded from AI inspection, screenshots, and launching.
     */
    val SENSITIVE_BLOCKED_PACKAGES: Set<String> = setOf(
        // Government / National Digital ID
        "sg.ndi.sp",                            // Singpass
        "sg.gov.tech.trace",
        "sg.gov.cpf.cpfmobile",                 // CPF Mobile
        "sg.gov.mof.iras",                      // IRAS
        "sg.gov.ica.myica",                     // MyICA
        "com.gov.my.mysejahtera",
        "cn.gov.tax.its",                       // China Individual Income Tax
        "cn.gov.pbc.dcep",                      // e-CNY

        // Singapore & Regional Banking / Payments
        "com.dbs.sg.dbsmbanking",               // DBS digibank SG
        "com.dbs.dbspaylah",                    // DBS PayLah!
        "com.dbs.hk.dbsmbanking",
        "com.ocbc.mobile",                      // OCBC Digital
        "com.ocbc.payanyone",
        "com.uob.mighty.app",                   // UOB TMRW
        "com.uob.tmrw",
        "com.sc.mobilebanking.sg",              // Standard Chartered SG
        "com.citibank.mobile.sg",               // Citibank SG
        "com.citi.citimobile",
        "com.hsbc.hsbcsingapore",               // HSBC SG
        "uk.co.hsbc.hsbcukmobilebanking",
        "com.maybank2u.life",                   // Maybank
        "com.maybank.sg",
        "com.gxs.bank",                         // GXS Bank
        "com.trustbank.sg",                     // Trust Bank SG
        "com.maribank.sg",                      // MariBank SG
        "com.revolut.revolut",                  // Revolut
        "com.transferwise.android",             // Wise
        "com.paypal.android.p2pmobile",         // PayPal
        "com.chase.sig.android",                // Chase
        "com.infonow.bofa",                     // Bank of America
        "com.wf.wellsfargomobile",              // Wells Fargo
        "com.konylabs.capitalone",              // Capital One
        "com.icbc",                             // ICBC
        "com.chinamworld.main",                 // CCB
        "com.chinamworld.bocmbci",              // BOC
        "cmb.pb",                               // CMB
        "com.android.bankabc",                  // ABC
        "com.eg.android.AlipayGphone",          // Alipay

        // Brokerage / Trading / Crypto Wallets
        "com.moomoo.trade",                     // Moomoo
        "cn.futu.trader",                       // Futubull
        "com.tigerbrokers.stock",               // Tiger Trade
        "com.webull.android",                   // Webull
        "at.interactivebrokers.android",        // Interactive Brokers
        "com.robinhood.android",                // Robinhood
        "com.schwab.mobile",                    // Charles Schwab
        "com.fidelity.android",                 // Fidelity
        "com.binance.dev",                      // Binance
        "com.coinbase.android",                 // Coinbase
        "com.okinc.okex.gp",                    // OKX
        "com.bybit.app",                        // Bybit
        "io.metamask",                          // MetaMask
        "com.wallet.crypto.trustapp",           // Trust Wallet

        // Password Managers, 2FA Authenticators & System Wallets
        "com.onepassword.android",              // 1Password
        "com.agilebits.onepassword",
        "com.x8bit.bitwarden",                  // Bitwarden
        "com.lastpass.lpandroid",               // LastPass
        "com.dashlane",                         // Dashlane
        "keepass2android.keepass2android",      // Keepass2Android
        "com.kunzisoft.keepass.free",           // KeePassDX
        "com.google.android.apps.authenticator2", // Google Authenticator
        "com.authy.authy",                      // Authy
        "com.azure.authenticator",              // Microsoft Authenticator
        "com.duosecurity.duomobile",            // Duo Mobile
        "com.samsung.android.samsungpass",      // Samsung Pass
        "com.samsung.android.spay",             // Samsung Wallet / Pay
        "com.google.android.apps.walletnfcrel"  // Google Wallet
    )

    /**
     * Package prefixes covering regional variants of banking, government, trading, and vault apps.
     */
    val SENSITIVE_PACKAGE_PREFIXES: List<String> = listOf(
        "com.dbs.",
        "com.ocbc.",
        "com.uob.",
        "com.hsbc.",
        "com.citibank.",
        "com.sc.mobilebanking.",
        "com.maybank.",
        "sg.ndi.",
        "sg.gov.",
        "cn.gov.",
        "com.moomoo.",
        "cn.futu.",
        "com.onepassword.",
        "com.agilebits.onepassword",
        "com.samsung.android.samsungpass",
        "com.samsung.android.spay"
    )

    private val SENSITIVE_BLOCKED_PACKAGES_LOWER: Set<String> =
        SENSITIVE_BLOCKED_PACKAGES.map { it.lowercase() }.toSet()

    private val SENSITIVE_PACKAGE_PREFIXES_LOWER: List<String> =
        SENSITIVE_PACKAGE_PREFIXES.map { it.lowercase() }

    /**
     * Normalized app-name aliases blocked at open_app time even before PackageManager resolution.
     * Kept specific to avoid false positives on normal productivity/news/game apps.
     */
    private val SENSITIVE_APP_QUERY_TOKENS: Set<String> = setOf(
        "singpass", "dbs", "digibank", "paylah", "ocbc", "uob", "tmrw",
        "hsbc", "citibank", "maybank", "gxs bank", "trust bank", "maribank",
        "revolut", "wise", "paypal", "chase", "bank of america", "wells fargo",
        "alipay", "支付宝", "数字人民币", "个人所得税",
        "工商银行", "建设银行", "中国银行", "招商银行", "农业银行",
        "moomoo", "futu", "futubull", "富途", "tiger trade", "webull", "ibkr",
        "interactive brokers", "robinhood", "binance", "coinbase", "okx", "metamask",
        "1password", "bitwarden", "lastpass", "dashlane", "keepass",
        "google authenticator", "microsoft authenticator", "authy", "duo mobile",
        "samsung pass", "samsung wallet", "samsung pay", "google wallet", "google pay"
    )

    fun isSensitivePackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return false
        if (pkg in SENSITIVE_BLOCKED_PACKAGES_LOWER) return true
        return SENSITIVE_PACKAGE_PREFIXES_LOWER.any { pkg.startsWith(it) }
    }

    fun isSensitiveComponent(componentOrPkg: String?): Boolean {
        val raw = componentOrPkg?.trim().orEmpty()
        if (raw.isEmpty()) return false
        val pkg = raw.substringBefore('/')
        return isSensitivePackage(pkg)
    }

    fun isSensitiveQuery(query: String?): Boolean {
        val normalized = query?.trim()?.lowercase()?.replace(Regex("\\s+"), " ").orEmpty()
        if (normalized.isEmpty()) return false
        if (isSensitiveComponent(normalized)) return true
        if (normalized in SENSITIVE_APP_QUERY_TOKENS) return true
        return SENSITIVE_APP_QUERY_TOKENS.any { token ->
            if (token.all { it.code < 128 && (it.isLetterOrDigit() || it == ' ') }) {
                Regex("(^|[^a-z0-9])${Regex.escape(token)}([^a-z0-9]|$)").containsMatchIn(normalized)
            } else {
                normalized.contains(token)
            }
        }
    }

    fun blockedReasonForPackage(packageName: String): String {
        return "BLOCKED_SECURITY_GATE: Protected sensitive app detected ($packageName). Banking, trading, government ID, wallet, and password manager apps are strictly excluded."
    }

    fun blockedReasonForQuery(query: String, resolvedPackage: String? = null): String {
        val target = resolvedPackage?.takeIf { it.isNotBlank() } ?: query.trim()
        return "BLOCKED_SECURITY_GATE: Refused to launch protected app ($target). Banking, trading, government ID, wallet, and password manager apps are strictly excluded."
    }
}
