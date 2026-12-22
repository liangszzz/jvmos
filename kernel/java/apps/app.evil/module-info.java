module app.evil {
    requires jkern.kernel;
    provides jkern.api.App with app.evil.EvilApp;
}
