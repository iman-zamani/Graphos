# Applied to SFML 2.6.2's src/SFML/Window/OSX/SFWindowController.mm when it is downloaded
# (see CMakeLists.txt): windows with a title bar (the control panel) get a Retina OpenGL
# surface, borderless ones (the full-screen drawing overlay) keep the 1x surface.
# Only the line in -initWithMode:andStyle: changes (the method that has `style`).
/m_fullscreen = ((style/,/m_highDpi/s/m_highDpi = [A-Z]*;/m_highDpi = (style \& sf::Style::Titlebar) ? YES : NO;/
