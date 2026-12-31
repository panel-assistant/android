package android.webkit;

/** Host JsResult recording whether a WebChromeClient confirmed or canceled a dialog. */
public class JsResult {
    private boolean confirmed;
    private boolean canceled;

    public JsResult() {}

    public final void confirm() {
        confirmed = true;
    }

    public final void cancel() {
        canceled = true;
    }

    public boolean isConfirmed() {
        return confirmed;
    }

    public boolean isCanceled() {
        return canceled;
    }
}
