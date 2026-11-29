# F-Droid listing

ScreenStream keeps the short and full descriptions for its F-Droid listing in [`metadata/android/`](metadata/android/). F-Droid reads these files from the source checkout for the release it builds. Include listing updates in the release tag so they appear in the F-Droid client and on the website. [F-Droid metadata guide](https://f-droid.org/docs/All_About_Descriptions_Graphics_and_Screenshots/#in-the-applications-source-repository)

## Updating descriptions

1. Start with [`en-US`](metadata/android/en-US/), the fallback locale. Use the [project README](../README.md) for the product overview and the relevant streaming module documentation for mode-specific details. Describe the `FDroid` build and its MJPEG and RTSP modes.
2. Keep `short_description.txt` on one line and within 80 characters. Keep `full_description.txt` within 4,000 characters. Use UTF-8 plain text with headings, blank lines and `•` bullets. Keep each mode's features and limitations together, with shared requirements at the end.
3. Update the affected translations in the same change. Each supported listing locale has both description files. Match the English meaning and structure while using natural wording in each language.

## Catalog overrides

Entries in `fdroiddata` take precedence over the source files here. If the catalog still shows older text after it has indexed the release, check the package YAML and locale overrides. [F-Droid metadata precedence](https://f-droid.org/docs/All_About_Descriptions_Graphics_and_Screenshots/#precedence)
