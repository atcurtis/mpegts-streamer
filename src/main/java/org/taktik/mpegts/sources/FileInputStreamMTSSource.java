package org.taktik.mpegts.sources;

import com.google.common.base.Preconditions;

import java.io.*;

public class FileInputStreamMTSSource extends InputStreamMTSSource implements ResettableMTSSource {

    private final File sourceFile;

    protected FileInputStreamMTSSource(File source, InputStream inputStream) throws IOException {
        super(inputStream);
        sourceFile = source;
    }

    @Override
    public void reset() throws Exception {
        closeInternal();
        inputStream = new FileInputStream(sourceFile);
    }

    public static FileInputStreamMTSSourceBuilder builder() {
        return new FileInputStreamMTSSourceBuilder();
    }

    public static class FileInputStreamMTSSourceBuilder extends InputStreamMTSSourceBuilder {
        private File file;

        protected FileInputStreamMTSSourceBuilder() {
        }

        public FileInputStreamMTSSourceBuilder setFile(File file) throws FileNotFoundException {
            this.file = file;
            return (FileInputStreamMTSSourceBuilder) setInputStream(new FileInputStream(this.file));
        }

        public FileInputStreamMTSSource build() throws IOException {
            Preconditions.checkNotNull(file, "File cannot be null");
            Preconditions.checkNotNull(inputStream, "InputStream cannot be null");
            return new FileInputStreamMTSSource(file, inputStream);
        }
    }

}
