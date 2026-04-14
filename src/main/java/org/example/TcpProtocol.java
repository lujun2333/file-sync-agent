package org.example;

final class TcpProtocol {
    static final int MAGIC = 0x46534131;
    static final int VERSION = 2;

    private TcpProtocol() {
    }

    enum RequestType {
        FILE,
        HEARTBEAT
    }

    enum Status {
        OK,
        ERR
    }
}
