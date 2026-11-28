package android.print;

import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.IOException;

/**
 * Writes the output of a {@link PrintDocumentAdapter} straight to a file, without the system print dialog.
 * It has to live in the android.print package because the result callbacks have package-private constructors.
 * This isn't a public API and may be rejected on some devices, so callers must catch Throwable and have a fallback.
 * Must be called on the main thread.
 */
public final class DdgPdfFileWriter {

    public interface Listener {
        void onResult(boolean success);
    }

    private DdgPdfFileWriter() {
    }

    public static void write(
            final PrintDocumentAdapter adapter,
            final PrintAttributes attributes,
            final File file,
            final Listener listener
    ) {
        adapter.onStart();
        adapter.onLayout(null, attributes, new CancellationSignal(), new PrintDocumentAdapter.LayoutResultCallback() {
            @Override
            public void onLayoutFinished(PrintDocumentInfo info, boolean changed) {
                try {
                    writePages(adapter, file, listener);
                } catch (Throwable t) {
                    finish(adapter, listener, false);
                }
            }

            @Override
            public void onLayoutFailed(CharSequence error) {
                finish(adapter, listener, false);
            }
        }, null);
    }

    private static void writePages(
            final PrintDocumentAdapter adapter,
            final File file,
            final Listener listener
    ) throws IOException {
        final ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(
                file,
                ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE
        );
        adapter.onWrite(new PageRange[]{PageRange.ALL_PAGES}, descriptor, new CancellationSignal(),
                new PrintDocumentAdapter.WriteResultCallback() {
                    @Override
                    public void onWriteFinished(PageRange[] pages) {
                        close(descriptor);
                        finish(adapter, listener, file.length() > 0);
                    }

                    @Override
                    public void onWriteFailed(CharSequence error) {
                        close(descriptor);
                        finish(adapter, listener, false);
                    }
                });
    }

    private static void close(ParcelFileDescriptor descriptor) {
        try {
            descriptor.close();
        } catch (IOException ignored) {
            // nothing to recover
        }
    }

    private static void finish(PrintDocumentAdapter adapter, Listener listener, boolean success) {
        adapter.onFinish();
        listener.onResult(success);
    }
}
