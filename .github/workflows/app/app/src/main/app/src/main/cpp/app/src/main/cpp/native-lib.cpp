#include <jni.h>
#include <vector>
#include <cmath>
#include <queue>
#include <algorithm>
#include <omp.h>

#define PI 3.14159265358979323846

struct Node {
    int r, c;
    double gCost, fCost;
    bool operator>(const Node& other) const { return fCost > other.fCost; }
};

extern "C" JNIEXPORT jintArray JNICALL
Java_com_pro_geocommand_MainActivity_analyzeRfAndViewshedNative(
        JNIEnv* env, jobject,
        jfloatArray demArray, jint width, jint height,
        jint txRow, jint txCol, jdouble txHeightMeters,
        jdouble freqMhz, jdouble txPowerDbm, jdouble pixelSizeMeters,
        jint maxSteps, jboolean opticalOnly) {

    jfloat* dem = env->GetFloatArrayElements(demArray, nullptr);
    std::vector<jint> colors(width * height, 0x00000000);

    if (txRow >= 0 && txRow < height && txCol >= 0 && txCol < width) {
        double txElev = dem[txRow * width + txCol] + txHeightMeters;

        #pragma omp parallel for schedule(dynamic)
        for (int i = 0; i < 1440; ++i) {
            double angleRad = (i * 0.25) * PI / 180.0;
            double cosA = std::cos(angleRad);
            double sinA = std::sin(angleRad);
            double maxElevAngle = -90.0;

            for (int step = 1; step <= maxSteps; ++step) {
                int c = static_cast<int>(txCol + step * cosA);
                int r = static_cast<int>(txRow + step * sinA);
                if (c < 0 || c >= width || r < 0 || r >= height) break;

                double distMeters = step * pixelSizeMeters;
                double targetElev = dem[r * width + c];
                double earthDrop = (distMeters * distMeters) / (2.0 * 6371000.0 * (4.0 / 3.0));
                double effectiveElev = targetElev - earthDrop;
                double currentAngle = std::atan2(effectiveElev - txElev, distMeters) * 180.0 / PI;

                bool isVisible = (currentAngle >= maxElevAngle);
                if (isVisible) maxElevAngle = currentAngle;

                if (opticalOnly) {
                    colors[r * width + c] = isVisible ? 0x9000FF00 : 0x70FF0000;
                } else {
                    double fspl = 20.0 * std::log10(distMeters / 1000.0) + 20.0 * std::log10(freqMhz) + 32.44;
                    double rxPower = txPowerDbm - fspl;
                    if (!isVisible) {
                        double angleDiff = maxElevAngle - currentAngle;
                        rxPower -= (18.0 + angleDiff * 3.0);
                    }
                    if (rxPower >= -70.0) colors[r * width + c] = 0xA000FF00;
                    else if (rxPower >= -90.0) colors[r * width + c] = 0xA0FFFF00;
                    else if (rxPower >= -110.0) colors[r * width + c] = 0xA0FF6600;
                }
            }
        }
    }

    env->ReleaseFloatArrayElements(demArray, dem, JNI_ABORT);
    jintArray result = env->NewIntArray(width * height);
    env->SetIntArrayRegion(result, 0, width * height, colors.data());
    return result;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_pro_geocommand_MainActivity_analyzeSlopeNative(
        JNIEnv* env, jobject,
        jfloatArray demArray, jint width, jint height, jdouble pixelSizeMeters) {

    jfloat* dem = env->GetFloatArrayElements(demArray, nullptr);
    std::vector<jint> colors(width * height, 0x00000000);

    #pragma omp parallel for collapse(2)
    for (int r = 1; r < height - 1; ++r) {
        for (int c = 1; c < width - 1; ++c) {
            double dzdx = ((dem[(r - 1) * width + (c + 1)] + 2 * dem[r * width + (c + 1)] + dem[(r + 1) * width + (c + 1)]) -
                           (dem[(r - 1) * width + (c - 1)] + 2 * dem[r * width + (c - 1)] + dem[(r + 1) * width + (c - 1)])) / (8.0 * pixelSizeMeters);
            double dzdy = ((dem[(r + 1) * width + (c - 1)] + 2 * dem[(r + 1) * width + c] + dem[(r + 1) * width + (c + 1)]) -
                           (dem[(r - 1) * width + (c - 1)] + 2 * dem[(r - 1) * width + c] + dem[(r - 1) * width + (c + 1)])) / (8.0 * pixelSizeMeters);

            double slopeDeg = std::atan(std::sqrt(dzdx * dzdx + dzdy * dzdy)) * 180.0 / PI;

            if (slopeDeg < 10.0) colors[r * width + c] = 0x8000C853;
            else if (slopeDeg < 25.0) colors[r * width + c] = 0x80FFD600;
            else if (slopeDeg < 40.0) colors[r * width + c] = 0x80FF6D00;
            else colors[r * width + c] = 0x90D50000;
        }
    }

    env->ReleaseFloatArrayElements(demArray, dem, JNI_ABORT);
    jintArray result = env->NewIntArray(width * height);
    env->SetIntArrayRegion(result, 0, width * height, colors.data());
    return result;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_pro_geocommand_MainActivity_findOptimalPathNative(
        JNIEnv* env, jobject,
        jfloatArray demArray, jint width, jint height,
        jint startR, jint startC, jint endR, jint endC,
        jdouble pixelSizeMeters, jdouble maxSlopeDeg) {

    jfloat* dem = env->GetFloatArrayElements(demArray, nullptr);
    int totalCells = width * height;
    std::vector<double> gScore(totalCells, 1e18);
    std::vector<int> cameFrom(totalCells, -1);

    std::priority_queue<Node, std::vector<Node>, std::greater<Node>> openSet;
    int startIdx = startR * width + startC;
    int endIdx = endR * width + endC;

    gScore[startIdx] = 0.0;
    openSet.push({startR, startC, 0.0, std::hypot(endR - startR, endC - startC) * pixelSizeMeters});

    int dr[8] = {-1, 1, 0, 0, -1, -1, 1, 1};
    int dc[8] = {0, 0, -1, 1, -1, 1, -1, 1};

    while (!openSet.empty()) {
        Node curr = openSet.top();
        openSet.pop();
        int currIdx = curr.r * width + curr.c;

        if (currIdx == endIdx) break;
        if (curr.gCost > gScore[currIdx]) continue;

        double currElev = dem[currIdx];

        for (int i = 0; i < 8; ++i) {
            int nr = curr.r + dr[i];
            int nc = curr.c + dc[i];
            if (nr < 0 || nr >= height || nc < 0 || nc >= width) continue;

            int nextIdx = nr * width + nc;
            double dist = (dr[i] != 0 && dc[i] != 0) ? pixelSizeMeters * 1.4142 : pixelSizeMeters;
            double elevDiff = std::abs(dem[nextIdx] - currElev);
            double slope = std::atan2(elevDiff, dist) * 180.0 / PI;

            if (slope > maxSlopeDeg) continue;

            double penalty = 1.0 + std::pow(slope / 10.0, 2.5);
            double tentativeG = gScore[currIdx] + dist * penalty;

            if (tentativeG < gScore[nextIdx]) {
                cameFrom[nextIdx] = currIdx;
                gScore[nextIdx] = tentativeG;
                double fCost = tentativeG + std::hypot(endR - nr, endC - nc) * pixelSizeMeters;
                openSet.push({nr, nc, tentativeG, fCost});
            }
        }
    }

    std::vector<int> pathIndices;
    int curr = endIdx;
    while (curr != -1) {
        pathIndices.push_back(curr);
        if (curr == startIdx) break;
        curr = cameFrom[curr];
    }
    std::reverse(pathIndices.begin(), pathIndices.end());

    env->ReleaseFloatArrayElements(demArray, dem, JNI_ABORT);
    jintArray result = env->NewIntArray(pathIndices.size());
    env->SetIntArrayRegion(result, 0, pathIndices.size(), pathIndices.data());
    return result;
}
