import PropTypes from 'prop-types';

export const lifecycleModelProps = {
  subscribe: PropTypes.func.isRequired,
  getSnapshot: PropTypes.func.isRequired,
  start: PropTypes.func.isRequired,
  stop: PropTypes.func.isRequired,
};
