import Foundation

/// Opt-in popularity telemetry hook (TELEMETRY.md).
/// Off by default (`KwayriConfig.telemetry.enabled == false`).
/// The sender implementation is intentionally left empty until wired separately;
/// until then nothing is recorded or transmitted.
func createTelemetry(
    config: TelemetryConfig,
    origin: String,
    lang: String,
    key: String?
) -> KwayriTelemetry? {
    _ = (config, origin, lang, key)
    return nil
}
