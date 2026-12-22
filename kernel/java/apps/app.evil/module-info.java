module app.evil {
    requires jvmos.kernel;
    provides jvmos.api.App with app.evil.EvilApp;
}
