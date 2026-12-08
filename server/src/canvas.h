#pragma once
#include <SFML/Graphics.hpp>
#include <cstdint>
#include <vector>

// Line: like Pen, but always one straight line from where the pen went down to where it is now.
enum class Tool : char { Pen = 'P', Highlighter = 'H', Eraser = 'E', Line = 'L' };

struct StrokeStyle {
    sf::Color color = sf::Color::White; // straight (non-premultiplied) RGBA
    float width = 6.f;                  // in screen pixels
    Tool tool = Tool::Pen;
};

// The drawing. All textures hold PREMULTIPLIED alpha.
//
//  base      committed strokes
//  layer     the stroke being drawn, as coverage (white, alpha = coverage). Drawn with MAX
//            blending so overlapping pieces of one stroke never darken (matters for the
//            translucent highlighter and for antialiased joints).
//  composite base + layer tinted with the stroke colour (or erasing). This is what is shown.
//
// Points are smoothed with quadratic curves through the midpoints of consecutive samples,
// exactly like the Android app does, so both sides draw the same shape.
class Canvas {
public:
    bool create(sf::Vector2u size);
    sf::Vector2u size() const { return m_size; }

    void setStyle(const StrokeStyle& style);
    void penDown(sf::Vector2f p);
    void penMove(sf::Vector2f p);
    void penUp();
    void clear();
    void undo();
    void removeStroke(std::size_t fromEnd);  // 0 = the last stroke
    bool hasInk() const { return !m_strokes.empty() || m_drawing; }

    // Once per frame. Returns true if anything changed; `dirty` is the area to re-show.
    bool flush(sf::IntRect& dirty);
    sf::RenderTexture& composite() { return m_composite; }

    // Reads part of the composite as top-down RGBA rows (premultiplied).
    void readPixels(const sf::IntRect& rect, std::vector<uint8_t>& rgba);

private:
    struct Stroke {
        StrokeStyle style;
        std::vector<sf::Vector2f> points;
    };

    // geometry
    void emitDot(sf::Vector2f c);
    void emitSegment(sf::Vector2f a, sf::Vector2f b);
    void emitLine(sf::Vector2f a, sf::Vector2f b);
    void emitQuad(sf::Vector2f p0, sf::Vector2f c, sf::Vector2f p1);
    void vertex(sf::Vector2f p, float alpha);
    void addPoint(sf::Vector2f p);   // smoothing step shared by live drawing and replay
    void finishPoints();

    void drawPendingGeometry();
    void bakeLayer(const StrokeStyle& style);
    void recompose();
    void rebuild();                  // after undo
    void markDirty(sf::FloatRect r);
    void markAllDirty();

    sf::Vector2u m_size;
    sf::RenderTexture m_base, m_layer, m_composite;

    std::vector<Stroke> m_strokes;
    StrokeStyle m_style;
    Stroke m_current;
    bool m_drawing = false;
    float m_radius = 3.f;

    sf::VertexArray m_tris{sf::Triangles};
    sf::Vector2f m_lastEmitted;
    bool m_changed = false;
    bool m_dirtyAll = false;
    bool m_hasDirty = false;
    sf::FloatRect m_dirty;
    sf::FloatRect m_lineBounds;  // where the current straight line was drawn last frame
};
