package android.net;

import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** A local socket with an opt-in far end for tests; otherwise it does nothing, as the SDK stub does. */
public class LocalSocket implements Closeable {
    /** The far end of the sockets a test lets the app open. */
    public interface Peer {
        InputStream input();
        OutputStream output();
        void close();
    }

    public interface Server {
        /** Answers one connection, or throws as a refused connect does. */
        Peer accept() throws IOException;
    }

    /** Null, the usual state, leaves every socket inert. */
    public static volatile Server server;
    /** Sockets that asked to connect and have not been closed since. */
    public static final java.util.concurrent.atomic.AtomicInteger open = new java.util.concurrent.atomic.AtomicInteger();

    private Peer peer;
    private boolean counted;

    public LocalSocket() {}
    public LocalSocket(int type) {}

    public void connect(LocalSocketAddress endpoint) throws IOException {
        Server current = server;
        if (current == null) return;
        synchronized (this) { counted = true; }
        open.incrementAndGet();
        peer = current.accept();
    }
    public InputStream getInputStream() throws IOException { return peer == null ? null : peer.input(); }
    public OutputStream getOutputStream() throws IOException { return peer == null ? null : peer.output(); }
    @Override public void close() throws IOException {
        synchronized (this) {
            if (!counted) return;
            counted = false;
        }
        open.decrementAndGet();
        if (peer != null) peer.close();
    }
    /** The far end is root's, as the helper's is; the SDK stub's credentials all read zero. */
    public Credentials getPeerCredentials() throws IOException { return peer == null ? null : new Credentials(0, 0, 0); }
    public void shutdownInput() throws IOException {}
    public void shutdownOutput() throws IOException {}
    public void setSoTimeout(int timeout) throws IOException {}
    public int getSoTimeout() throws IOException { return 0; }
    public void setSendBufferSize(int size) throws IOException {}
    public int getSendBufferSize() throws IOException { return 0; }
    public FileDescriptor getFileDescriptor() { return null; }
    public boolean isConnected() { return peer != null; }
}
