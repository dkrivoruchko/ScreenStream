package info.dvkr.screenstream

import android.app.Application

// Skip ScreenStreamApp.onCreate and its production Koin graph in Robolectric tests.
internal class ScreenStreamTestApplication : Application()
