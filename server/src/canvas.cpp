#include "canvas.h"

#include <SFML/OpenGL.hpp>
#include <algorithm>
#include <cmath>
#include <cstring>

namespace {
const sf::BlendMode kMax(sf::BlendMode::One, sf::BlendMode::One, sf::BlendMode::Max);
const sf::BlendMode kOver(sf::BlendMode::One, sf::BlendMode::OneMinusSrcAlpha);   // premultiplied "over"
const sf::BlendMode kErase(sf::BlendMode::Zero, sf::BlendMode::OneMinusSrcAlpha); // dst *= 1 - coverage

float len(sf::Vector2f v) { return std::sqrt(v.x * v.x + v.y * v.y); }
sf::Vector2f mid(sf::Vector2f a, sf::Vector2f b) { return (a + b) * 0.5f; }

sf::Color premultiplied(sf::Color c) {
    return sf::Color(static_cast<sf::Uint8>(c.r * c.a / 255), static_cast<sf::Uint8>(c.g * c.a / 255),
                     static_cast<sf::Uint8>(c.b * c.a / 255), c.a);
}
} // namespace

bool Canvas::create(sf::Vector2u size) {
    m_size = size;
    for (sf::RenderTexture* rt : {&m_base, &m_layer, &m_composite}) {
        if (!rt->create(size.x, size.y)) return false;
        rt->clear(sf::Color::Transparent);
        rt->display();
    }
    return true;
}

// ---------------------------------------------------------------------------
// Geometry: antialiased round-capped segments built from triangles.
// Every shape gets a 1px feathered rim (alpha 1 -> 0) instead of relying on MSAA.
// ---------------------------------------------------------------------------
void Canvas::vertex(sf::Vector2f p, float alpha) {
    auto v = static_cast<sf::Uint8>(std::clamp(alpha, 0.f, 1.f) * 255.f + 0.5f);
    m_tris.append(sf::Vertex(p, sf::Color(v, v, v, v)));
}

void Canvas::emitDot(sf::Vector2f c) {
    const float r = m_radius;
    const float core = std::max(r - 0.5f, 0.f);
    const float outer = r + 0.5f;
    const float a = std::min(1.f, r * 2.f); // very thin brushes fade instead of vanishing
    const int n = std::clamp(static_cast<int>(outer * 2.5f), 10, 64);
    const float step = 6.2831853f / n;
    for (int i = 0; i < n; ++i) {
        sf::Vector2f d0(std::cos(i * step), std::sin(i * step));
        sf::Vector2f d1(std::cos((i + 1) * step), std::sin((i + 1) * step));
        if (core > 0.f) {
            vertex(c, a); vertex(c + d0 * core, a); vertex(c + d1 * core, a);
        }
        // feathered rim
        vertex(c + d0 * core, a); vertex(c + d1 * core, a); vertex(c + d1 * outer, 0.f);
        vertex(c + d0 * core, a); vertex(c + d1 * outer, 0.f); vertex(c + d0 * outer, 0.f);
    }
    markDirty(sf::FloatRect(c.x - outer - 1, c.y - outer - 1, 2 * outer + 2, 2 * outer + 2));
}

void Canvas::emitSegment(sf::Vector2f a, sf::Vector2f b) {
    sf::Vector2f d = b - a;
    float l = len(d);
    if (l > 0.01f) {
        const float r = m_radius;
        const float core = std::max(r - 0.5f, 0.f);
        const float outer = r + 0.5f;
        const float al = std::min(1.f, r * 2.f);
        sf::Vector2f n(-d.y / l, d.x / l);
        // core
        if (core > 0.f) {
            vertex(a + n * core, al); vertex(b + n * core, al); vertex(b - n * core, al);
            vertex(a + n * core, al); vertex(b - n * core, al); vertex(a - n * core, al);
        }
        // feathered sides
        for (float s : {1.f, -1.f}) {
            vertex(a + n * (s * core), al); vertex(b + n * (s * core), al); vertex(b + n * (s * outer), 0.f);
            vertex(a + n * (s * core), al); vertex(b + n * (s * outer), 0.f); vertex(a + n * (s * outer), 0.f);
        }
        float minX = std::min(a.x, b.x) - outer - 1, minY = std::min(a.y, b.y) - outer - 1;
        float maxX = std::max(a.x, b.x) + outer + 1, maxY = std::max(a.y, b.y) + outer + 1;
        markDirty(sf::FloatRect(minX, minY, maxX - minX, maxY - minY));
    }
    emitDot(b); // round joint / cap
}

void Canvas::emitLine(sf::Vector2f a, sf::Vector2f b) {
    emitSegment(a, b);
    m_lastEmitted = b;
}

void Canvas::emitQuad(sf::Vector2f p0, sf::Vector2f c, sf::Vector2f p1) {
    float l = len(c - p0) + len(p1 - c);
    int steps = std::clamp(static_cast<int>(std::ceil(l / 2.5f)), 1, 64);
    sf::Vector2f prev = p0;
    for (int i = 1; i <= steps; ++i) {
        float t = static_cast<float>(i) / steps, u = 1.f - t;
        sf::Vector2f q = p0 * (u * u) + c * (2.f * u * t) + p1 * (t * t);
        emitSegment(prev, q);
        prev = q;
    }
    m_lastEmitted = p1;
}

// Midpoint quadratic smoothing:
//   line  p0 -> mid(p0,p1)
//   curve mid(p[i-1],p[i]) --(control p[i])--> mid(p[i],p[i+1])  for each new point
//   line  mid(p[n-2],p[n-1]) -> p[n-1]  when the pen lifts
void Canvas::addPoint(sf::Vector2f p) {
    auto& pts = m_current.points;
    if (!pts.empty() && len(p - pts.back()) < 0.5f) return; // ignore jitter
    pts.push_back(p);
    const size_t n = pts.size();
    if (n == 1) {
        emitDot(p);
        m_lastEmitted = p;
    } else if (n == 2) {
        emitLine(pts[0], mid(pts[0], pts[1]));
    } else {
        emitQuad(mid(pts[n - 3], pts[n - 2]), pts[n - 2], mid(pts[n - 2], pts[n - 1]));
    }
}

void Canvas::finishPoints() {
    auto& pts = m_current.points;
    if (pts.size() >= 2) emitLine(m_lastEmitted, pts.back());
}

// ---------------------------------------------------------------------------
// Stroke lifecycle
// ---------------------------------------------------------------------------
void Canvas::setStyle(const StrokeStyle& style) {
    if (m_drawing) penUp();
    m_style = style;
}

void Canvas::penDown(sf::Vector2f p) {
    if (m_drawing) penUp();
    m_drawing = true;
    m_current = Stroke{m_style, {}};
    m_radius = std::max(m_style.width, 0.5f) / 2.f;
    m_lineBounds = sf::FloatRect(p.x - m_radius - 2.f, p.y - m_radius - 2.f, 2 * m_radius + 4.f, 2 * m_radius + 4.f);
    addPoint(p);
    m_changed = true;
}

void Canvas::penMove(sf::Vector2f p) {
    if (!m_drawing) {
        penDown(p);
        return;
    }
    if (m_current.style.tool == Tool::Line) {
        // Rubber band: redraw the stroke layer as one line from the start to here.
        const sf::Vector2f start = m_current.points.front();
        markDirty(m_lineBounds);  // the previous line must disappear
        m_tris.clear();
        m_layer.clear(sf::Color::Transparent);
        m_layer.display();
        m_current.points.clear();
        addPoint(start);
        addPoint(p);
        finishPoints();
        const float r = m_radius + 2.f;
        m_lineBounds = sf::FloatRect(std::min(start.x, p.x) - r, std::min(start.y, p.y) - r,
                                     std::abs(p.x - start.x) + 2 * r, std::abs(p.y - start.y) + 2 * r);
        m_changed = true;
        return;
    }
    addPoint(p);
    m_changed = true;
}

void Canvas::penUp() {
    if (!m_drawing) return;
    finishPoints();
    drawPendingGeometry();
    bakeLayer(m_current.style);
    m_strokes.push_back(std::move(m_current));
    m_current = Stroke{};
    m_drawing = false;
    m_changed = true;
}

void Canvas::clear() {
    m_drawing = false;
    m_current = Stroke{};
    m_strokes.clear();
    m_tris.clear();
    m_base.clear(sf::Color::Transparent);
    m_base.display();
    m_layer.clear(sf::Color::Transparent);
    m_layer.display();
    markAllDirty();
}

void Canvas::undo() {
    if (m_drawing) penUp();
    if (m_strokes.empty()) return;
    m_strokes.pop_back();
    rebuild();
}

void Canvas::removeStroke(std::size_t fromEnd) {
    if (m_drawing) penUp();
    if (fromEnd >= m_strokes.size()) return;
    m_strokes.erase(m_strokes.end() - 1 - static_cast<std::ptrdiff_t>(fromEnd));
    rebuild();
}

void Canvas::rebuild() {
    m_base.clear(sf::Color::Transparent);
    m_base.display();
    std::vector<Stroke> strokes;
    strokes.swap(m_strokes);
    for (const Stroke& s : strokes) {
        m_current = Stroke{s.style, {}};
        m_radius = std::max(s.style.width, 0.5f) / 2.f;
        for (sf::Vector2f p : s.points) addPoint(p);
        finishPoints();
        drawPendingGeometry();
        bakeLayer(s.style);
    }
    m_current = Stroke{};
    m_strokes.swap(strokes);
    markAllDirty();
}

// ---------------------------------------------------------------------------
// Rendering
// ---------------------------------------------------------------------------
void Canvas::drawPendingGeometry() {
    if (m_tris.getVertexCount() == 0) return;
    m_layer.draw(m_tris, sf::RenderStates(kMax));
    m_layer.display();
    m_tris.clear();
}

void Canvas::bakeLayer(const StrokeStyle& style) {
    sf::Sprite sprite(m_layer.getTexture());
    if (style.tool == Tool::Eraser) {
        sprite.setColor(sf::Color::White);
        m_base.draw(sprite, sf::RenderStates(kErase));
    } else {
        sprite.setColor(premultiplied(style.color));
        m_base.draw(sprite, sf::RenderStates(kOver));
    }
    m_base.display();
    m_layer.clear(sf::Color::Transparent);
    m_layer.display();
}

void Canvas::recompose() {
    m_composite.clear(sf::Color::Transparent);
    m_composite.draw(sf::Sprite(m_base.getTexture()), sf::RenderStates(sf::BlendNone));
    if (m_drawing) {
        sf::Sprite sprite(m_layer.getTexture());
        if (m_current.style.tool == Tool::Eraser) {
            m_composite.draw(sprite, sf::RenderStates(kErase));
        } else {
            sprite.setColor(premultiplied(m_current.style.color));
            m_composite.draw(sprite, sf::RenderStates(kOver));
        }
    }
    m_composite.display();
}

void Canvas::markDirty(sf::FloatRect r) {
    if (!m_hasDirty) {
        m_dirty = r;
        m_hasDirty = true;
        return;
    }
    float l = std::min(m_dirty.left, r.left), t = std::min(m_dirty.top, r.top);
    float rr = std::max(m_dirty.left + m_dirty.width, r.left + r.width);
    float b = std::max(m_dirty.top + m_dirty.height, r.top + r.height);
    m_dirty = sf::FloatRect(l, t, rr - l, b - t);
}

void Canvas::markAllDirty() {
    m_dirtyAll = true;
    m_changed = true;
}

bool Canvas::flush(sf::IntRect& dirty) {
    if (!m_changed) return false;
    drawPendingGeometry();
    recompose();

    if (m_dirtyAll) {
        dirty = sf::IntRect(0, 0, static_cast<int>(m_size.x), static_cast<int>(m_size.y));
    } else if (m_hasDirty) {
        int l = std::max(0, static_cast<int>(std::floor(m_dirty.left)));
        int t = std::max(0, static_cast<int>(std::floor(m_dirty.top)));
        int r = std::min(static_cast<int>(m_size.x), static_cast<int>(std::ceil(m_dirty.left + m_dirty.width)));
        int b = std::min(static_cast<int>(m_size.y), static_cast<int>(std::ceil(m_dirty.top + m_dirty.height)));
        dirty = sf::IntRect(l, t, std::max(0, r - l), std::max(0, b - t));
    } else {
        dirty = sf::IntRect();
    }
    m_changed = m_dirtyAll = m_hasDirty = false;
    return true;
}

void Canvas::readPixels(const sf::IntRect& rect, std::vector<uint8_t>& rgba) {
    rgba.resize(static_cast<size_t>(rect.width) * rect.height * 4);
    if (rect.width <= 0 || rect.height <= 0) return;
    if (!m_composite.setActive(true)) return;
    glPixelStorei(GL_PACK_ALIGNMENT, 1);
    // OpenGL's origin is bottom-left: SFML row y lives at GL row (H - 1 - y).
    const int glY = static_cast<int>(m_size.y) - rect.top - rect.height;
    glReadPixels(rect.left, glY, rect.width, rect.height, GL_RGBA, GL_UNSIGNED_BYTE, rgba.data());
    m_composite.setActive(false);
    // flip to top-down
    const size_t row = static_cast<size_t>(rect.width) * 4;
    std::vector<uint8_t> tmp(row);
    for (int y = 0; y < rect.height / 2; ++y) {
        uint8_t* a = rgba.data() + y * row;
        uint8_t* b = rgba.data() + (rect.height - 1 - y) * row;
        std::memcpy(tmp.data(), a, row);
        std::memcpy(a, b, row);
        std::memcpy(b, tmp.data(), row);
    }
}
