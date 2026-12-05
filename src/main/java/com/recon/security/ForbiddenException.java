package com.recon.security;

/** The current user may not do this (mapped to HTTP 403). */
public class ForbiddenException extends RuntimeException {
    public ForbiddenException(String message) { super(message); }
}
