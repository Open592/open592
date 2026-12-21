package org.open592.runtime.pack200;

import java.io.IOException;

sealed interface BandCodec permits BhsdCodec, RunCodec, PopulationCodec {

    int[] decode(byte[] data, int[] posRef, int count) throws IOException;
}
