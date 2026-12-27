# F-Droid listing

Edit the descriptions in [`metadata/android/`](metadata/android/), one directory per locale. Include changes in the release tag. F-Droid reads the [latest release it knows about](https://f-droid.org/docs/All_About_Descriptions_Graphics_and_Screenshots/#in-the-applications-source-repository).

## Updating descriptions

1. Start with [`en-US`](metadata/android/en-US/), F-Droid's fallback locale. Describe only the `FDroid` build (MJPEG, RTSP and VNC).
2. Use UTF-8 plain text. Keep `short_description.txt` to one line of up to 80 characters without a final period.
3. Keep `full_description.txt` within 4,000 characters. Use headings, blank lines and `•` bullets. Group each mode's features and limitations together. Put shared requirements last.
4. Maintain both files in each supported locale. Update affected translations in the same change. Match the English meaning and structure, but use natural wording.

F-Droid cuts off text that exceeds these limits.

## If the listing still shows old text

Check which release F-Droid indexed. In [`fdroiddata`](https://f-droid.org/docs/All_About_Descriptions_Graphics_and_Screenshots/#precedence), the package YAML fields `Summary` and `Description` take priority over localized `summary.txt` and `description.txt`. Both sources take priority over the corresponding text here.
