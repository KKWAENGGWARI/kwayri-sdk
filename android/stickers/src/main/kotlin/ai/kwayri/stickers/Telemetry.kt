package ai.kwayri.stickers

/**
 * Opt-in popularity telemetry hook (TELEMETRY.md).
 * Off by default (`KwayriConfig.telemetry.enabled == false`).
 * The sender implementation is intentionally left empty until wired separately;
 * until then nothing is recorded or transmitted.
 */
internal fun createTelemetry(
    @Suppress("UNUSED_PARAMETER") config: TelemetryConfig,
    @Suppress("UNUSED_PARAMETER") origin: String,
    @Suppress("UNUSED_PARAMETER") lang: String,
    @Suppress("UNUSED_PARAMETER") key: String?
): KwayriTelemetry? {
    return null
}
