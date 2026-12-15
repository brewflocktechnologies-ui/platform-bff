package com.brewflock.platformbff.session;

import java.io.Serializable;

/** Who is signed in, as the web app may see it. No token, no role other than the one the screens need. */
public record SignedInUser(String id, String name, String email, boolean platformAdmin) implements Serializable {
}
