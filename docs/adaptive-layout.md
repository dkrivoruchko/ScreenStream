# Adaptive layout on Android

ScreenStream adapts to the current app window in portrait and landscape. The first eligible separating or occluding fold takes priority over the main screen’s width rules. Content respects system bars, display cutouts and desktop window controls.

| Window or transition | ScreenStream behavior |
| --- | --- |
| App window below 840 dp wide with no dividing hinge | The overview and settings share one scroll area. |
| App window at least 840 dp wide with no dividing hinge | The overview and settings sit side by side regardless of height. The two panes and their divider use up to 1440 dp in total, centered in the usable area. The app window can grow wider. The outer margins are outside both scroll areas. |
| Book posture or vertical hinge | When both regions are usable, the overview and settings sit on opposite sides of the hinge. |
| Tabletop posture or horizontal hinge | When both regions are usable, the header sits above the hinge and the main scroll area and capture action sit below it. A banner can appear above the hinge if at least half of the upper region remains available for the header. |
| Hinge leaves only one usable region | The main screen uses that region for either hinge orientation, including on a flat dual-screen device. |
| Desktop, freeform or split-screen window | The layout follows the current app window as it is resized, maximized or restored. The same width, height and hinge rules apply. |
| Short or very tight window | When the header and body share a region below 480 dp of usable height, the banner is hidden and the header can scroll with the content. Essential controls should stay reachable in tight windows. Visual polish is best effort at extreme sizes. |
| Opening an adaptive overlay | A fold that defines a physical pane places the overlay in a dialog within that pane. Otherwise, a window at least 600 dp wide and 480 dp tall uses a centered dialog. If either dimension falls below its threshold, the overlay uses a bottom sheet. In windows at least 600 dp wide, the sheet is capped at 480 dp. |
| Resizing or folding with an adaptive overlay open | The open overlay applies the same rules to the current window and can switch between a dialog and a bottom sheet. |
| QR previews, exit and update confirmation | These overlays always use dialogs. |
| Pressing Escape with an adaptive overlay open in a desktop window | Escape dismisses the overlay or goes back one page if the overlay has its own Back action. Editors that save on dismissal can apply valid changes when closed with Escape. |
| Rotating, folding, unfolding or resizing | The goal is to preserve the current task, draft input and scroll position through reflow and Android screen recreation. The combined view and each split pane keep separate scroll positions, so switching layouts can change which section is visible. If the scroll range shrinks, the previous position may no longer be reachable. |
| Showing the on-screen keyboard or changing window insets | Keep the active input and its controls reachable. The goal is to restore editing focus and the keyboard when a transition interrupts typing. A change in posture or overlay presentation can move focus or close the keyboard even when the draft is preserved. |
| Changing size or posture during active capture | Capture should continue through supported rotation, fold and unfold transitions and window resizing while the Android projection stays active. The output should follow the orientation and proportions of the captured region, accounting for the user’s framing, rotation and sizing choices. |

The combined, overview and settings scroll areas show a transient scrollbar while their content scrolls. The capture action, when available, stays fixed over a fade at the bottom of the primary scroll area, and the last item can scroll clear of it. The app update bar appears at the top of the main screen header when needed.

The Play Store build reserves space for a banner while it loads. If the initial request fails with no ad or the empty space remains visible for a total of 15 seconds in the foreground, the app removes the reserved space. In the stacked layout, the usual 8 dp gap remains between the method selector and the first card. Waiting for consent information and SDK startup counts toward the limit. Time spent in a consent form or with the banner hidden does not. A refresh error alone leaves a loaded banner in place.

Once the empty space is removed, the banner stays hidden on that screen through rotation, resizing, method changes and returning from the background. A newly opened screen can request a banner immediately.

## Android and Google Play baseline

Beginning in April 2027, new and updated standard apps on Google Play must meet Tier 3 adaptive quality on foldables. [Google Play announcement](https://developer.android.com/blog/posts/google-play-adaptive-quality-standards)

Relevant Tier 3 criteria include filling the app window, preserving state including the keyboard through combined configuration changes, keeping visible UI updated when unfocused in multi-window mode, basic external input support, and correctly oriented and proportioned screen capture. The breakpoints and pane arrangements above are ScreenStream product choices. [Android Tier 3 criteria](https://developer.android.com/develop/adaptive-apps/quality-guidelines/adaptive-app-quality/tier-3)
