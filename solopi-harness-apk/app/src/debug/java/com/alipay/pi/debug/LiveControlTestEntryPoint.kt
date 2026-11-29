package com.alipay.pi.debug

import com.alipay.pi.testing.LiveControlCoordinator
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Debug-only access for opt-in disposable-device integration tests. */
@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface LiveControlTestEntryPoint {
    fun coordinator(): LiveControlCoordinator
}
