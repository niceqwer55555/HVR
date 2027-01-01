#pragma once

#include <cmath>
#include <cstring>

#include <openxr/openxr.h>

// 列主序 4x4 矩阵，m[col * 4 + row]。
struct Mat4 {
    float m[16];
};

inline Mat4 mat4Identity() {
    Mat4 r{};
    r.m[0] = r.m[5] = r.m[10] = r.m[15] = 1.0f;
    return r;
}

inline Mat4 mat4Multiply(const Mat4& a, const Mat4& b) {
    Mat4 r{};
    for (int col = 0; col < 4; ++col) {
        for (int row = 0; row < 4; ++row) {
            float s = 0.0f;
            for (int k = 0; k < 4; ++k) s += a.m[k * 4 + row] * b.m[col * 4 + k];
            r.m[col * 4 + row] = s;
        }
    }
    return r;
}

inline Mat4 mat4Translation(float x, float y, float z) {
    Mat4 r = mat4Identity();
    r.m[12] = x;
    r.m[13] = y;
    r.m[14] = z;
    return r;
}

inline Mat4 mat4Scale(float x, float y, float z) {
    Mat4 r = mat4Identity();
    r.m[0] = x;
    r.m[5] = y;
    r.m[10] = z;
    return r;
}

inline Mat4 mat4RotationY(float radians) {
    Mat4 r = mat4Identity();
    const float c = cosf(radians);
    const float s = sinf(radians);
    // R_y 的列主序：col0 = (c, 0, -s)，col2 = (s, 0, c)
    r.m[0] = c;
    r.m[2] = -s;
    r.m[8] = s;
    r.m[10] = c;
    return r;
}

inline Mat4 mat4RotationX(float radians) {
    Mat4 r = mat4Identity();
    const float c = cosf(radians);
    const float s = sinf(radians);
    // R_x 的列主序：col1 = (0, c, s)，col2 = (0, -s, c)
    r.m[5] = c;
    r.m[6] = s;
    r.m[9] = -s;
    r.m[10] = c;
    return r;
}

inline Mat4 mat4RotationZ(float radians) {
    Mat4 r = mat4Identity();
    const float c = cosf(radians);
    const float s = sinf(radians);
    // R_z 的列主序：col0 = (c, s, 0)，col1 = (-s, c, 0)
    r.m[0] = c;
    r.m[1] = s;
    r.m[4] = -s;
    r.m[5] = c;
    return r;
}

// 位姿（LOCAL 空间）→ 局部到世界的矩阵。
inline Mat4 mat4FromPose(const XrPosef& p) {
    Mat4 r = mat4Identity();
    const float x = p.orientation.x, y = p.orientation.y, z = p.orientation.z, w = p.orientation.w;
    const float xx = x * x, yy = y * y, zz = z * z;
    const float xy = x * y, xz = x * z, yz = y * z;
    const float wx = w * x, wy = w * y, wz = w * z;
    r.m[0] = 1.0f - 2.0f * (yy + zz);
    r.m[1] = 2.0f * (xy + wz);
    r.m[2] = 2.0f * (xz - wy);
    r.m[4] = 2.0f * (xy - wz);
    r.m[5] = 1.0f - 2.0f * (xx + zz);
    r.m[6] = 2.0f * (yz + wx);
    r.m[8] = 2.0f * (xz + wy);
    r.m[9] = 2.0f * (yz - wx);
    r.m[10] = 1.0f - 2.0f * (xx + yy);
    r.m[12] = p.position.x;
    r.m[13] = p.position.y;
    r.m[14] = p.position.z;
    r.m[15] = 1.0f;
    return r;
}

// 视图矩阵 = 位姿矩阵的刚体逆（转置旋转 + 平移取负）。
inline Mat4 mat4ViewFromPose(const XrPosef& p) {
    const Mat4 pose = mat4FromPose(p);
    Mat4 v = mat4Identity();
    for (int col = 0; col < 3; ++col) {
        for (int row = 0; row < 3; ++row) {
            v.m[col * 4 + row] = pose.m[row * 4 + col];
        }
    }
    v.m[12] = -(v.m[0] * pose.m[12] + v.m[1] * pose.m[13] + v.m[2] * pose.m[14]);
    v.m[13] = -(v.m[4] * pose.m[12] + v.m[5] * pose.m[13] + v.m[6] * pose.m[14]);
    v.m[14] = -(v.m[8] * pose.m[12] + v.m[9] * pose.m[13] + v.m[10] * pose.m[14]);
    return v;
}

// 与 xrMatrix4x4f_CreateProjectionFov 等价的 OpenGL 投影（深度 -1..1）。
inline Mat4 mat4PerspectiveFov(const XrFovf& fov, float nearZ, float farZ) {
    Mat4 r{};
    const float tanLeft = tanf(fov.angleLeft);
    const float tanRight = tanf(fov.angleRight);
    const float tanDown = tanf(fov.angleDown);
    const float tanUp = tanf(fov.angleUp);
    const float tanWidth = tanRight - tanLeft;
    const float tanHeight = tanUp - tanDown;
    const float offsetX = tanRight + tanLeft;
    const float offsetY = tanUp + tanDown;
    r.m[0] = 2.0f / tanWidth;
    r.m[5] = 2.0f / tanHeight;
    r.m[8] = offsetX / tanWidth;
    r.m[9] = offsetY / tanHeight;
    r.m[10] = -(farZ + nearZ) / (farZ - nearZ);
    r.m[11] = -1.0f;
    r.m[14] = -(2.0f * farZ * nearZ) / (farZ - nearZ);
    r.m[15] = 0.0f;
    return r;
}

inline void xrRotateVector(const XrQuaternionf& q, const XrVector3f& v, XrVector3f* out) {
    const XrVector3f qv{q.x, q.y, q.z};
    // t = 2 * cross(q.xyz, v)
    const float tx = 2.0f * (qv.y * v.z - qv.z * v.y);
    const float ty = 2.0f * (qv.z * v.x - qv.x * v.z);
    const float tz = 2.0f * (qv.x * v.y - qv.y * v.x);
    // v' = v + q.w * t + cross(q.xyz, t)
    out->x = v.x + q.w * tx + (qv.y * tz - qv.z * ty);
    out->y = v.y + q.w * ty + (qv.z * tx - qv.x * tz);
    out->z = v.z + q.w * tz + (qv.x * ty - qv.y * tx);
}
