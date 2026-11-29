Chart Analyzer - Android app (built automatically by GitHub Actions)

Every push to main builds a new APK: repo > Releases > latest build > ChartAnalyzer.apk

Auto-detected from the screen (on-device OCR): asset, payout %, timeframe (M1/M5/S30...), time zone (UTC-3...) and the platform clock.
Tap the TIMEFRAME chip to set it manually, long-press to go back to auto.
AUTO mode re-analyzes ~12 s before each new candle.
Tune detection: Config + classify() in CandleExtractor.kt, regexes in ScreenReader.kt.

CWRV strategy (from the PDF "Candle Wicks Reading with Volume")
- The app reads the last 3 candles (wicks, colours) and the volume bars under them: Cwrv.kt (rules), VolumeExtractor.kt (bars).
- The Volume indicator MUST be switched on in the trading app, otherwise no signal is given.
- Rule 1 (similar / one-side / opposite wicks), Rule 2 + "123" (colour change), Rule 3 (length), Official/Unofficial 123.
- LAST TRADE card shows WIN / LOSS / TIE of the most recent trade plus the last 8 results.

Trend filter (Trend.kt)
- TREND = straight-line drift + EMA5/EMA13 + last 5 vs previous 5 closes; at least 2 of 3 votes must agree (UP / DOWN), else SIDEWAYS.
- With TREND FILTER ON a CWRV signal is only given when it points WITH the trend. Against the trend, or in a sideways market, the status line says "Skipped".

STRATEGY LAB (Strategies.kt, Lab.kt)
- Six strategies are scored on every scan: CWRV, Pullback, RSI+BB, Engulf S/R and two controls (Follow last, Fade last).
- Each is replayed over the candles on screen and compared with the candle that really followed (one-candle trade). Every candle is counted once.
- A strategy is PROVEN only with 100+ results and a win rate whose 99.5 % lower bound is above the break-even of the payout (76 % -> 56.8 %).
- Signals are shown only from PROVEN strategies. SHOW UNPROVEN displays the best untested one, clearly labelled. Zoom the chart out (40+ candles) to learn faster.
