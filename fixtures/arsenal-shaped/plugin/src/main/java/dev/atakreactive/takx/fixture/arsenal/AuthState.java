package dev.atakreactive.takx.fixture.arsenal;

/** The session: the token and who it is for. Any thread. */
final class AuthState
{
    private String token;
    private String user;
    private String error;

    synchronized String token()
    {
        return token;
    }

    synchronized void signedIn(String token, String user)
    {
        this.token = token;
        this.user = user;
        this.error = null;
    }

    synchronized void failed(String error)
    {
        this.token = null;
        this.user = null;
        this.error = error;
    }

    synchronized void signedOut()
    {
        token = null;
        user = null;
        error = null;
    }

    /** {@code {"signedIn":..,"user":..,"error":..}}, what getAuthState() returns and the auth event carries. */
    synchronized String json()
    {
        return "{\"signedIn\":" + (token != null) + ",\"user\":" + Json.str(user) + ",\"error\":" + Json.str(error) + "}";
    }
}
