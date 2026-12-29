# Preview 2 UI checks

HIG Doctor scanned the Android UI source in `main/src/ui`. The final scan passed with the failure threshold set to moderate.

| Scan | Code files | Critical | Serious | Moderate | Total concerns |
| --- | ---: | ---: | ---: | ---: | ---: |
| Preview 1 | 53 | 6 | 1 | 14 | 21 |
| Preview 2 | 54 | 0 | 0 | 0 | 0 |

The tool reports counts by severity. It does not calculate a percentage. The six image findings included existing labels the scanner missed across line breaks and decorative images. The update makes those declarations explicit. Other changes include switch semantics and shared theme colors and type styles.

Robolectric rendered screens with sample data in light and dark modes, including a narrow 320 dp layout with 150% font scaling. Automated tests check key foreground and background contrast pairs. Physical device testing, TalkBack and live server verification remain open. The static scan alone cannot establish WCAG conformance.
