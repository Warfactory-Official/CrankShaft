// Arguments: source records, target records (scatter), address of the count or 0 for the capacity, capacity, scratch,
// token, digit. Scratch: the token of the last sort that found an inversion, then 16 histogram uints and after all of
// those 16 prefix uints per 128 records of capacity.
#define _FLW_SORT_GROUP 128u

uint _flw_sortCount() {
    uint count = flw_arg(2u);
    uint capacity = flw_arg(3u);
    return count == 0u ? capacity : min(flw_heap[count], capacity);
}

bool _flw_sortNeeded() {
    return flw_heap[flw_arg(4u)] == flw_arg(5u);
}

uint _flw_sortHistogram(uint group) {
    return flw_arg(4u) + 1u + group * 16u;
}

uint _flw_sortPrefix(uint group) {
    return _flw_sortHistogram((flw_arg(3u) + _FLW_SORT_GROUP - 1u) / _FLW_SORT_GROUP + group);
}

uvec4 _flw_sortLoad(uint records, uint index) {
    uint at = records + index * 4u;
    return uvec4(flw_heap[at], flw_heap[at + 1u], flw_heap[at + 2u], flw_heap[at + 3u]);
}

void _flw_sortStore(uint records, uint index, uvec4 record) {
    uint at = records + index * 4u;
    flw_heap[at] = record.x;
    flw_heap[at + 1u] = record.y;
    flw_heap[at + 2u] = record.z;
    flw_heap[at + 3u] = record.w;
}

bool _flw_sortGreater(uvec4 left, uvec4 right) {
    return left.y > right.y || (left.y == right.y && left.x > right.x);
}

uint _flw_sortDigit(uvec4 record) {
    uint digit = flw_arg(6u);
    return ((digit < 8u ? record.x : record.y) >> ((digit & 7u) * 4u)) & 15u;
}
