package com.openwallet.core.exceptions;

/** The address is well formed, but the coin's network doesn't enforce SegWit yet. */
public class SegwitNotActiveException extends AddressMalformedException {
    public SegwitNotActiveException(String message) {
        super(message);
    }
}
