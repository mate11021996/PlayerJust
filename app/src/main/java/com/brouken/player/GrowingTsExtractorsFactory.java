/*
 * Copyright (C) 2026 OpenAI
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.brouken.player;

import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.text.SubtitleParser;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.extractor.ts.GrowingTsExtractor;
import androidx.media3.extractor.ts.TsExtractor;

/**
 * Keeps all normal extractors unchanged, replacing only the MPEG-TS extractor for a growing
 * local recording.
 */
final class GrowingTsExtractorsFactory implements ExtractorsFactory {
    private final DefaultExtractorsFactory delegate;
    private final GrowingTsDataSource.State lengthState;
    private final int tsExtractorFlags;
    private final int timestampSearchBytes;

    GrowingTsExtractorsFactory(
            DefaultExtractorsFactory delegate,
            GrowingTsDataSource.State lengthState,
            int tsExtractorFlags,
            int timestampSearchBytes) {
        this.delegate = delegate;
        this.lengthState = lengthState;
        this.tsExtractorFlags = tsExtractorFlags;
        this.timestampSearchBytes = timestampSearchBytes;
    }

    @Override
    public Extractor[] createExtractors() {
        Extractor[] extractors = delegate.createExtractors();
        for (int i = 0; i < extractors.length; i++) {
            if (extractors[i] instanceof TsExtractor) {
                extractors[i] = new GrowingTsExtractor(
                        TsExtractor.MODE_SINGLE_PMT,
                        tsExtractorFlags,
                        SubtitleParser.Factory.UNSUPPORTED,
                        new TimestampAdjuster(0),
                        new DefaultTsPayloadReaderFactory(0),
                        timestampSearchBytes,
                        lengthState);
                break;
            }
        }
        return extractors;
    }
}
