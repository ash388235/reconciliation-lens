package com.recon.review;

/** The reconciliation is approved; changes are refused (HTTP 409) until an approver rejects it. */
public class ReviewLockedException extends RuntimeException {
    public ReviewLockedException(String message) { super(message); }
}
