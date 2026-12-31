package com.sonofnos.remit;

class Rejected extends RuntimeException {
    final int status;

    Rejected(int status, String message) {
        super(message);
        this.status = status;
    }
}
