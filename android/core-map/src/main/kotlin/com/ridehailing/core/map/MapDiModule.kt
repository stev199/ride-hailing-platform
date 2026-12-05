package com.ridehailing.core.map

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * core-map DI: the venue catalog source (bundled asset in production, empty in JVM
 * tests - the test constructs the ViewModel with its own Source directly).
 */
@Module
@InstallIn(SingletonComponent::class)
object MapDiModule {

    @Provides
    @Singleton
    fun venueCatalogSource(@ApplicationContext context: Context): VenueCatalog.Source =
        VenueCatalog.AssetSource(context)
}
