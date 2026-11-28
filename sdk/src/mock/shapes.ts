import type { ShapesBridge } from '../types';
import { log, mockUid } from './util';

function add(kind: string, prefix: string, optionsJson: string): string {
  const uid = mockUid(optionsJson, prefix);
  log(`${kind}:`, JSON.parse(optionsJson), '→ uid:', uid);
  return uid;
}

export const shapesMock: ShapesBridge = {
  addShape(optionsJson: string) {
    return add('addShape', 'mock-shape', optionsJson);
  },
  addCircle(optionsJson: string) {
    return add('addCircle', 'mock-circle', optionsJson);
  },
  addEllipse(optionsJson: string) {
    return add('addEllipse', 'mock-ellipse', optionsJson);
  },
  addRectangle(optionsJson: string) {
    return add('addRectangle', 'mock-rect', optionsJson);
  },
  updateShape(uid: string, optionsJson: string) {
    log('updateShape:', uid, JSON.parse(optionsJson));
    return 'true';
  },
  removeShape(uid: string) {
    log('removeShape:', uid);
    return 'true';
  },
  getPluginShapes() {
    log('getPluginShapes');
    return '[]';
  },
};
