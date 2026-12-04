package com.ridehailing.app

import android.app.Application
import dagger.hilt.android.HiltAndroidApp

/** Unified phone app (one APK, two modes): boots the Hilt SingletonComponent graph. */
@HiltAndroidApp
class RideApplication : Application()
