package com.ridehailing.mesh.android

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * M-4c slice 2 (services + UX): the mesh Hilt surface. The consent card and the
 * diagnostics card live in core-map (they are settings-surface UI), but the
 * stores they drive are mesh-android's - this module provides the binding so
 * the apps' Hilt graphs satisfy both cards without the UI module knowing
 * anything beyond the store APIs.
 */

/** Dedicated prefs file so mesh consent survives/clears independently of session/theme. */
@Qualifier
@Retention(AnnotationRetention.RUNTIME)
annotation class MeshDataStore

@Module
@InstallIn(SingletonComponent::class)
object MeshDataModule {

    @Provides
    @Singleton
    @MeshDataStore
    fun meshDataStore(@ApplicationContext context: Context): DataStore<Preferences> =
        PreferenceDataStoreFactory.create { context.preferencesDataStoreFile("mesh") }

    @Provides
    @Singleton
    fun consentStore(@MeshDataStore store: DataStore<Preferences>): ConsentStore =
        ConsentStore(store)

    /** M-4c slice 1 identity storage (atomic private-dir files). */
    @Provides
    @Singleton
    fun meshStateStore(@ApplicationContext context: android.content.Context): com.ridehailing.mesh.android.persist.MeshStateStore =
        com.ridehailing.mesh.android.persist.AndroidMeshFiles.stateStore(context)

    /** The device mesh identity (AndroidKeyStore-wrapped blob, D79). */
    @Provides
    @Singleton
    fun meshOriginKeyStore(
        store: com.ridehailing.mesh.android.persist.MeshStateStore,
    ): com.ridehailing.mesh.android.persist.MeshOriginKeyStore {
        val (wrap, unwrap) = com.ridehailing.mesh.android.persist.AndroidMeshFiles.keyWrap()
        return com.ridehailing.mesh.android.persist.MeshOriginKeyStore(store, wrap, unwrap)
    }
}

/**
 * Instrumentation access to the mesh singletons (the GATE 4 emulator cells).
 * Declared in the MAIN source set: the app's Hilt component implements it, so
 * androidTest code can reach the REAL app-scoped stores (an androidTest-
 * declared EntryPoint cannot be implemented by the app's own component -
 * the r63 shard runs proved the ClassCastException).
 */
@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
interface MeshAccessEntryPoint {
    fun meshRideSource(): MeshRideSource

    fun consentStore(): ConsentStore

    /** GATE 5 emulator cell (S5-C): the in-app bridge mesh node channel. */
    fun meshBridgeChannel(): MeshBridgeChannel
}

/**
 * Aggregate-only diagnostics feed (MESH_SPEC_PROMPT: "Drivers see only aggregate
 * counters, never per-rider data"). The transport/service layer calls [update]
 * when a beacon window completes; the diagnostics card collects [snapshot] and
 * derives the health badge via [MeshHealthRules.evaluate]. There is deliberately
 * NO richer surface: any future caller trying to push per-rider data through the
 * UI must fail at the type - [MeshDiagnosticsSnapshot] has only counts.
 */
class MeshDiagnosticsSource @Inject constructor() {
    private val state = MutableStateFlow(MeshDiagnosticsSnapshot())

    val snapshot: StateFlow<MeshDiagnosticsSnapshot> = state.asStateFlow()

    /** Transport/service hook: replace the whole snapshot (aggregate build). */
    fun update(snapshot: MeshDiagnosticsSnapshot) {
        state.value = snapshot
    }
}
