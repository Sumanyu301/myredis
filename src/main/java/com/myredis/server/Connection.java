package com.myredis.server;

import com.myredis.core.Transaction;

record Connection(QueryBuffer buffer, Transaction transaction) {

    Connection() {
        this(new QueryBuffer(), new Transaction());
    }
}
