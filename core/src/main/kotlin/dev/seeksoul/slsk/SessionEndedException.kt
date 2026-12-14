package dev.seeksoul.slsk

import java.io.IOException

/**
 * A request to a peer was dropped because the connection to the server ended (disconnect, lost
 * connection, logged in elsewhere). It says nothing about the peer: ask again after the next login.
 */
class SessionEndedException : IOException("Disconnected from the server")
