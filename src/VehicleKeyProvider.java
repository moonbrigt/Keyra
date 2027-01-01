package cn.keyra.community;

import org.json.JSONObject;

/**
 * One short-lived owner approval, backed by an authorized third-party SDK.
 * Implementations must not retain credentials, log responses or cache approvals.
 * Calls run on the worker thread. close() can also run on the UI thread and must
 * cancel outstanding work promptly. Neither a scan nor a link is user approval.
 */
public interface VehicleKeyProvider extends AutoCloseable {
    String createQr() throws Exception;
    boolean ownerApproved() throws Exception;
    /** Return exactly one authorized vehicle, only after positive owner consent. */
    JSONObject authorizedVehicle() throws Exception;
    @Override void close();
}
