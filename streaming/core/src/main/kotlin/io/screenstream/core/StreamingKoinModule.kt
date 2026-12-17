package io.screenstream.core

import org.koin.core.annotation.ComponentScan
import org.koin.core.annotation.Configuration
import org.koin.core.annotation.Module

/**
 * Registers Core's process-wide screen capture access, module manager and streaming settings.
 *
 * Load this module in Koin's global context before using Core. [Configuration] makes it discoverable when
 * `@KoinApplication` loads the `default` configuration.
 *
 * Supply the application `Context`, at least one
 * [StreamingModule][io.screenstream.core.module.StreamingModule] binding, one
 * [StreamingModuleNotifications][io.screenstream.core.module.StreamingModuleNotifications] provider and one
 * [ConsentRequestObserver][io.screenstream.core.capture.ConsentRequestObserver]. Supply a
 * [Logger][io.screenstream.shared.logging.Logger] factory that accepts one `Any` owner parameter.
 *
 * Register all modes before resolving the manager. [StreamingModuleManager.modules] is a snapshot. Core
 * collects module definitions by type. Give each definition a distinct primary Koin key. If several
 * definitions share the unqualified `StreamingModule` alias, allow overrides during registration or give each
 * definition a distinct qualifier.
 */
@Module
@Configuration
@ComponentScan(
    "io.screenstream.core.capture",
    "io.screenstream.core.manager",
    "io.screenstream.core.settings",
)
public class StreamingKoinModule
