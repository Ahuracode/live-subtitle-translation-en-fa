package dev.anilbeesetti.nextplayer.settings

import dev.anilbeesetti.nextplayer.core.domain.DomainModule
import dev.anilbeesetti.nextplayer.core.livecaptions.LiveCaptionsModule
import org.koin.core.annotation.ComponentScan
import org.koin.core.annotation.Module

@Module(includes = [DomainModule::class, LiveCaptionsModule::class])
@ComponentScan
class SettingsModule
