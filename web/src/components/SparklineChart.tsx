import React from 'react';
import type { PingSample } from '../types/router';

interface SparklineChartProps {
  samples: PingSample[];
}

export const SparklineChart: React.FC<SparklineChartProps> = ({ samples }) => {
  const width = 320;
  const height = 74;
  const list = samples.slice(-28);

  if (list.length === 0) {
    return (
      <div className="spark-empty">
        جاري تجميع نبضات الاستقرار الحية...
      </div>
    );
  }

  const maxPing = Math.max(
    180,
    ...list.map((s) => (s.ok && s.internetMs > 0 ? s.internetMs : 180))
  );

  const stepX = list.length > 1 ? width / (list.length - 1) : width;

  const points = list
    .map((s, idx) => {
      const x = Math.round(idx * stepX);
      const val = s.ok && s.internetMs > 0 ? s.internetMs : maxPing;
      const y = Math.round(height - 8 - ((Math.min(val, maxPing) / maxPing) * (height - 18)));
      return `${x},${y}`;
    })
    .join(' ');

  const areaPoints = `0,${height} ${points} ${width},${height}`;

  return (
    <div className="spark-wrap">
      <svg viewBox={`0 0 ${width} ${height}`} className="spark-svg" preserveAspectRatio="none">
        <defs>
          <linearGradient id="raotrArea" x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stopColor="#22d3ee" stopOpacity="0.38" />
            <stop offset="100%" stopColor="#22d3ee" stopOpacity="0.02" />
          </linearGradient>
        </defs>
        <polygon points={areaPoints} fill="url(#raotrArea)" />
        <polyline
          fill="none"
          stroke="#22d3ee"
          strokeWidth="2.4"
          strokeLinejoin="round"
          strokeLinecap="round"
          points={points}
        />
        {list.map((s, idx) => {
          const x = Math.round(idx * stepX);
          const val = s.ok && s.internetMs > 0 ? s.internetMs : maxPing;
          const y = Math.round(height - 8 - ((Math.min(val, maxPing) / maxPing) * (height - 18)));
          return (
            <circle
              key={`${s.timestamp}-${idx}`}
              cx={x}
              cy={y}
              r={s.ok ? 2.4 : 3.4}
              fill={s.ok ? '#10b981' : '#f43f5e'}
            />
          );
        })}
      </svg>
    </div>
  );
};
