Chart Analyzer - Android app (built automatically by GitHub Actions)

Every push to main builds a new APK: repo > Releases > latest build > ChartAnalyzer.apk

Auto-detected from the screen (on-device OCR): asset, payout %, timeframe (M1/M5/S30...), time zone (UTC-3...) and the platform clock.
Tap the TIMEFRAME chip to set it manually, long-press to go back to auto.
AUTO mode re-analyzes ~12 s before each new candle.
Tune detection: Config + classify() in CandleExtractor.kt, regexes in ScreenReader.kt.
