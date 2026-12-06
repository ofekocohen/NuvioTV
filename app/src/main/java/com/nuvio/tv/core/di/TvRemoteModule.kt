package com.nuvio.tv.core.di

import com.nuvio.tv.core.remote.AndroidTvRemoteDeviceMetadataProvider
import com.nuvio.tv.core.remote.AndroidTvRemotePlayerBindingFactory
import com.nuvio.tv.core.remote.AndroidTvRemoteToastNotifier
import com.nuvio.tv.core.remote.DefaultTvRemoteIdentitySource
import com.nuvio.tv.core.remote.NanoHttpdTvRemoteServerFactory
import com.nuvio.tv.core.remote.TvRemoteAdvertiser
import com.nuvio.tv.core.remote.TvRemoteController
import com.nuvio.tv.core.remote.TvRemoteControllerHost
import com.nuvio.tv.core.remote.TvRemoteDeviceMetadataProvider
import com.nuvio.tv.core.remote.TvRemoteIdentitySource
import com.nuvio.tv.core.remote.TvRemoteMdnsAdvertiser
import com.nuvio.tv.core.remote.TvRemotePlayerBindingFactory
import com.nuvio.tv.core.remote.TvRemoteServerFactory
import com.nuvio.tv.core.remote.TvRemoteToastNotifier
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class TvRemoteModule {

    @Binds
    @Singleton
    abstract fun bindTvRemoteController(impl: TvRemoteControllerHost): TvRemoteController

    @Binds
    @Singleton
    abstract fun bindTvRemoteAdvertiser(impl: TvRemoteMdnsAdvertiser): TvRemoteAdvertiser

    @Binds
    @Singleton
    abstract fun bindTvRemoteServerFactory(impl: NanoHttpdTvRemoteServerFactory): TvRemoteServerFactory

    @Binds
    @Singleton
    abstract fun bindTvRemoteIdentitySource(impl: DefaultTvRemoteIdentitySource): TvRemoteIdentitySource

    @Binds
    @Singleton
    abstract fun bindTvRemoteDeviceMetadataProvider(
        impl: AndroidTvRemoteDeviceMetadataProvider
    ): TvRemoteDeviceMetadataProvider

    @Binds
    @Singleton
    abstract fun bindTvRemoteToastNotifier(impl: AndroidTvRemoteToastNotifier): TvRemoteToastNotifier

    @Binds
    @Singleton
    abstract fun bindTvRemotePlayerBindingFactory(
        impl: AndroidTvRemotePlayerBindingFactory
    ): TvRemotePlayerBindingFactory
}
