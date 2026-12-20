package io.screenstream.mjpeg

import org.koin.core.annotation.ComponentScan
import org.koin.core.annotation.Configuration
import org.koin.core.annotation.Module

/**
 * Registers the MJPEG mode and its settings store as singletons in the default Koin configuration.
 * Each controller gets its own HTTP delivery and address monitor. Load the module before Core resolves the mode list.
 */
@Module
@Configuration
@ComponentScan
public class MjpegKoinModule
