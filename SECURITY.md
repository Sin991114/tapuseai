# Security Policy

## Security Architecture

TapUseAI handles sensitive capabilities (Android AccessibilityService, Shizuku shell UserService, and user LLM API keys) with strict boundaries:

1. **API Key Storage:** All provider API keys are encrypted at rest via `EncryptedSharedPreferences` backed by Android Keystore (`AES256-GCM`). Keys are never logged or transmitted anywhere except the user-selected LLM endpoint.
2. **Human-in-the-Loop Safeguards:** Irreversible actions (payments, financial transactions, deleting important data, messaging external contacts, or in-app purchases) are instructed to pause via `ask_user` for explicit confirmation.
3. **Protected App Exclusion:** Banking apps, password managers, and surfaces flagged with Android `FLAG_SECURE` are intentionally excluded and must never be bypassed.
4. **Scoped Background Isolation:** In Stealth mode, `VirtualDisplay` is created with `OWN_CONTENT_ONLY` and `DESTROY_CONTENT_ON_REMOVAL`, and `AccessibilityService` inspection is strictly scoped to the virtual `displayId`.
5. **No Access Control Bypass:** TapUseAI never defeats Android permission checks, lockscreen protections, or restricted settings programmatically. Users explicitly authorize Shizuku and Accessibility permissions through standard Android system UIs.

## Reporting a Vulnerability

If you discover a security issue (such as credential leakage, unsafe command injection in `VirtualDisplayUserService`, or IPC privilege escalation), please **do not** open a public issue. Instead, report it privately via GitHub Security Advisories on `Sin991114/tapuseai`.
