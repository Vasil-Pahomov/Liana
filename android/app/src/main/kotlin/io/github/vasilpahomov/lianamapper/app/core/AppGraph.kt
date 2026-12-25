package io.github.vasilpahomov.lianamapper.app.core

import io.github.vasilpahomov.lianamapper.base.model.GarlandSimulatorFactory
import io.github.vasilpahomov.lianamapper.base.model.MapCodec
import io.github.vasilpahomov.lianamapper.base.model.PreviewAnalyzer
import io.github.vasilpahomov.lianamapper.base.model.Reconstructor
import io.github.vasilpahomov.lianamapper.base.model.StationDecoderFactory
import io.github.vasilpahomov.lianamapper.recon.DefaultReconstructor
import io.github.vasilpahomov.lianamapper.vision.DefaultGarlandSimulatorFactory
import io.github.vasilpahomov.lianamapper.vision.DefaultMapCodec
import io.github.vasilpahomov.lianamapper.vision.DefaultPreviewAnalyzer
import io.github.vasilpahomov.lianamapper.vision.DefaultStationDecoderFactory

/**
 * The one place where the interfaces of :base meet their implementations in :recon and :vision. Everything here
 * is stateless and thread-safe, so one instance of each serves the whole process; the end-to-end tests take the
 * same bindings as the app.
 */
object AppGraph {
    val reconstructor: Reconstructor = DefaultReconstructor()
    val decoders: StationDecoderFactory = DefaultStationDecoderFactory()
    val analyzer: PreviewAnalyzer = DefaultPreviewAnalyzer()
    val codec: MapCodec = DefaultMapCodec()
    val simulators: GarlandSimulatorFactory = DefaultGarlandSimulatorFactory()
}
