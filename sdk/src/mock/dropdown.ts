import type { DropdownBridge } from '../types';
import { log } from './util';

export const dropdownMock: DropdownBridge = {
  closeDropdown() {
    log('closeDropdown');
  },
};
